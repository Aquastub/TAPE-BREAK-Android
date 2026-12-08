package com.tapebreak.android

import android.content.ContentResolver
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

/**
 * Synchronous file-to-file video pipeline. Always call from a worker thread.
 *
 * First milestone intentionally exports video-only MP4. Audio passthrough and exact
 * audio/video interleaving are a separate milestone; this class never silently claims
 * to preserve audio.
 */
internal class MediaCodecVhsProcessor(
    context: Context,
    private val onProgress: (Float) -> Unit = {},
    private val isCancelled: () -> Boolean = { false }
) {
    private val resolver: ContentResolver = context.contentResolver

    @Throws(IOException::class)
    fun process(input: Uri, output: Uri) {
        check(NativeBridge.isAvailable) { "Native VHS engine is unavailable" }
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputPfd: ParcelFileDescriptor? = null
        var outputPfd: ParcelFileDescriptor? = null
        var native: NativeBridge.VhsSession? = null
        var muxerStarted = false
        var encoderTrack = -1
        var inputDone = false
        var decoderDone = false
        var encoderDone = false
        var encoderInputEosQueued = false
        var frameRate = 30
        val pendingPts = ArrayDeque<Long>()

        try {
            inputPfd = resolver.openFileDescriptor(input, "r")\n                ?: throw IOException("Could not open input video")\n            extractor.setDataSource(inputPfd!!.fileDescriptor)
            var videoTrack = -1
            var sourceFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    sourceFormat = format
                    break
                }
            }
            require(videoTrack >= 0 && sourceFormat != null) { "Input has no video track" }
            extractor.selectTrack(videoTrack)

            frameRate = sourceFormat.getIntegerOrDefault(MediaFormat.KEY_FRAME_RATE, 30).coerceIn(1, 60)
            val durationUs = sourceFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)
            val decoderMime = sourceFormat.getString(MediaFormat.KEY_MIME)
                ?: error("Video MIME type is missing")
            decoder = MediaCodec.createDecoderByType(decoderMime)
            decoder.configure(sourceFormat, null, null, 0)
            decoder.start()

            val outputFd = resolver.openFileDescriptor(output, "rw")
                ?: throw IOException("Could not open output destination")
            outputFd.use { pfd ->
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val encodeFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, NativeBridge.WIDTH, NativeBridge.HEIGHT
                ).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                native = NativeBridge.createSession()

                val decoderInfo = MediaCodec.BufferInfo()
                val encoderInfo = MediaCodec.BufferInfo()
                var lastPts = 0L
                var framesSubmitted = 0L

                while (!encoderDone) {
                    check(!isCancelled()) { "Processing cancelled" }
                    var madeProgress = false

                    if (!inputDone) {
                        val inputIndex = decoder!!.dequeueInputBuffer(TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputIndex)
                                ?: error("Decoder input buffer unavailable")
                            inputBuffer.clear()
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                lastPts = extractor.sampleTime
                                decoder.queueInputBuffer(inputIndex, 0, size, lastPts, 0)
                                extractor.advance()
                            }
                            madeProgress = true
                        }
                    }

                    if (!decoderDone) {
                        val outputIndex = decoder!!.dequeueOutputBuffer(decoderInfo, TIMEOUT_US)
                        when {
                            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                            outputIndex >= 0 -> {
                                if (decoderInfo.size > 0) {
                                    val image = decoder.getOutputImage(outputIndex)
                                        ?: error("Decoder did not expose a YUV image")
                                    val rgb = image.useImage { imageToRgb24(it) }
                                    val scaled = scaleRgb24(rgb, image.width, image.height)
                                    val pts = decoderInfo.presentationTimeUs
                                    pendingPts.addLast(pts)
                                    val processed = native!!.process(scaled, 1, false)
                                    feedProcessedFrames(
                                        processed, pendingPts, encoder!!, encoderInfo,
                                        muxer!!, { track -> encoderTrack = track; muxerStarted = true },
                                        { muxerStarted }, frameRate
                                    )
                                    framesSubmitted++
                                    if (durationUs > 0L) {
                                        onProgress((pts.toFloat() / durationUs).coerceIn(0f, 0.95f))
                                    }
                                }
                                if ((decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    decoderDone = true
                                    val flushed = native!!.process(ByteArray(0), 0, true)
                                    feedProcessedFrames(
                                        flushed, pendingPts, encoder!!, encoderInfo,
                                        muxer!!, { track -> encoderTrack = track; muxerStarted = true },
                                        { muxerStarted }, frameRate
                                    )
                                }
                                decoder.releaseOutputBuffer(outputIndex, false)
                                madeProgress = true
                            }
                        }
                    }

                    if (decoderDone && !encoderInputEosQueued) {
                        val eosIndex = encoder!!.dequeueInputBuffer(TIMEOUT_US)
                        if (eosIndex >= 0) {
                            encoder.getInputBuffer(eosIndex)?.clear()
                            encoder.queueInputBuffer(
                                eosIndex, 0, 0, lastPts + 1,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            encoderInputEosQueued = true
                            madeProgress = true
                        }
                    }

                    val encodedIndex = encoder!!.dequeueOutputBuffer(encoderInfo, TIMEOUT_US)
                    when {
                        encodedIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "Encoder format changed after muxer start" }
                            encoderTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                            madeProgress = true
                        }
                        encodedIndex >= 0 -> {
                            val encoded = encoder.getOutputBuffer(encodedIndex)
                            if (encoded != null && encoderInfo.size > 0) {
                                check(muxerStarted) { "Encoder produced data before output format" }
                                encoded.position(encoderInfo.offset)
                                encoded.limit(encoderInfo.offset + encoderInfo.size)
                                muxer.writeSampleData(encoderTrack, encoded, encoderInfo)
                            }
                            if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone = true
                            }
                            encoder.releaseOutputBuffer(encodedIndex, false)
                            madeProgress = true
                        }
                    }
                    if (!madeProgress && decoderDone && !encoderDone) {
                        // Let the encoder drain; MediaCodec calls are bounded by TIMEOUT_US.
                    }
                }
                check(muxerStarted) { "No encoded video was produced" }
                onProgress(1f)
            }
        } finally {
            try { native?.close() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun imageToRgb24(image: android.media.Image): ByteArray {
        require(image.format == android.graphics.ImageFormat.YUV_420_888) {
            "Unsupported decoder image format: ${image.format}"
        }
        val width = image.width
        val height = image.height
        val crop = image.cropRect
        val y = image.planes[0]
        val u = image.planes[1]
        val v = image.planes[2]
        val out = ByteArray(width * height * 3)
        var dst = 0
        for (row in 0 until height) {
            val sy = (row + crop.top).coerceIn(0, height - 1)
            for (col in 0 until width) {
                val sx = (col + crop.left).coerceIn(0, width - 1)
                val yy = sample(y.buffer, y.rowStride, y.pixelStride, sx, sy)
                val uu = sample(u.buffer, u.rowStride, u.pixelStride, sx / 2, sy / 2)
                val vv = sample(v.buffer, v.rowStride, v.pixelStride, sx / 2, sy / 2)
                val c = max(0, yy - 16)
                val d = uu - 128
                val e = vv - 128
                out[dst++] = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255).toByte()
                out[dst++] = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255).toByte()
                out[dst++] = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    private fun sample(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, x: Int, y: Int): Int {
        return buffer.get(y * rowStride + x * pixelStride).toInt() and 0xff
    }

    private fun scaleRgb24(source: ByteArray, sourceWidth: Int, sourceHeight: Int): ByteArray {
        val out = ByteArray(NativeBridge.WIDTH * NativeBridge.HEIGHT * 3)
        for (y in 0 until NativeBridge.HEIGHT) {
            val sy = (y.toLong() * sourceHeight / NativeBridge.HEIGHT).toInt().coerceAtMost(sourceHeight - 1)
            for (x in 0 until NativeBridge.WIDTH) {
                val sx = (x.toLong() * sourceWidth / NativeBridge.WIDTH).toInt().coerceAtMost(sourceWidth - 1)
                val src = (sy * sourceWidth + sx) * 3
                val dst = (y * NativeBridge.WIDTH + x) * 3
                out[dst] = source[src]
                out[dst + 1] = source[src + 1]
                out[dst + 2] = source[src + 2]
            }
        }
        return out
    }

    private fun feedProcessedFrames(
        rgb: ByteArray,
        pendingPts: ArrayDeque<Long>,
        encoder: MediaCodec,
        info: MediaCodec.BufferInfo,
        muxer: MediaMuxer,
        onTrack: (Int) -> Unit,
        isMuxerStarted: () -> Boolean,
        frameRate: Int
    ) {
        val frameSize = NativeBridge.WIDTH * NativeBridge.HEIGHT * 3
        require(rgb.size % frameSize == 0) { "Native engine returned a partial RGB frame" }
        var offset = 0
        while (offset < rgb.size) {
            val index = encoder.dequeueInputBuffer(TIMEOUT_US)
            check(index >= 0) { "Encoder input queue is full" }
            val image = encoder.getInputImage(index)
                ?: error("Encoder does not support flexible YUV input images")
            image.useImage {
                rgb24ToYuv420(rgb, offset, it)
            }
            val pts = if (pendingPts.isEmpty()) 0L else pendingPts.removeFirst()
            encoder.queueInputBuffer(index, 0, 0, pts, 0)
            offset += frameSize
        }
    }

    private fun rgb24ToYuv420(rgb: ByteArray, offset: Int, image: android.media.Image) {
        val width = image.width
        val height = image.height
        require(width == NativeBridge.WIDTH && height == NativeBridge.HEIGHT)
        val planes = image.planes
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        var src = offset
        for (row in 0 until height) {
            for (col in 0 until width) {
                val r = rgb[src++].toInt() and 0xff
                val g = rgb[src++].toInt() and 0xff
                val b = rgb[src++].toInt() and 0xff
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yPlane.buffer.put(row * yPlane.rowStride + col * yPlane.pixelStride, yy.coerceIn(0, 255).toByte())
                if (row % 2 == 0 && col % 2 == 0) {
                    val uu = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val vv = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val ci = (row / 2) * uPlane.rowStride + (col / 2) * uPlane.pixelStride
                    uPlane.buffer.put(ci, uu.coerceIn(0, 255).toByte())
                    val vi = (row / 2) * vPlane.rowStride + (col / 2) * vPlane.pixelStride
                    vPlane.buffer.put(vi, vv.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    private inline fun <T> android.media.Image.useImage(block: (android.media.Image) -> T): T {
        try { return block(this) } finally { close() }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, fallback: Int): Int =
        if (containsKey(key)) getInteger(key) else fallback

    private fun MediaFormat.getLongOrDefault(key: String, fallback: Long): Long =
        if (containsKey(key)) getLong(key) else fallback

    private object MediaCodecInfo {
        const val COLOR_FormatYUV420Flexible = 0x7F420888
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
    }
}
