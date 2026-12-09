package com.tapebreak.android

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CameraActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var vhsPreviewView: VhsPreviewView
    private lateinit var status: TextView
    private lateinit var photoButton: Button
    private lateinit var recordButton: Button
    private lateinit var flashButton: Button
    private lateinit var processButton: Button
    private val liveExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var resetVhsSession = true
    private val liveRgbBuffer = ByteArray(NativeBridge.WIDTH * NativeBridge.HEIGHT * 3)
    private val yXOffsets = IntArray(NativeBridge.WIDTH)
    private val chromaXOffsets = IntArray(NativeBridge.WIDTH)
    private var cachedCropLeft = -1
    private var cachedCropTop = -1
    private var cachedCropWidth = -1
    private var cachedCropHeight = -1
    private var liveSession: NativeBridge.VhsSession? = null
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var recording: androidx.camera.video.Recording? = null
    private var lastVideoUri: Uri? = null
    @Volatile private var frontCamera = false
    private var flashOn = false
    private var fpsWindowStartMs = 0L
    private var fpsFrameCount = 0
    private var conversionNanosTotal = 0L
    private var nativeNanosTotal = 0L
    private var displayNanosTotal = 0L

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else status.text = "Camera permission is required."
        }

    private val exportPicker =
        registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { output ->
            val input = lastVideoUri
            if (output != null && input != null) {
                processButton.isEnabled = false
                status.text = "Applying VHS processing…"
                Thread {
                    try {
                        MediaCodecVhsProcessor(this).process(input, output)
                        runOnUiThread { status.text = "VHS export saved successfully." }
                    } catch (error: Exception) {
                        runOnUiThread {
                            status.text = "VHS export failed: ${error.message ?: error.javaClass.simpleName}"
                        }
                    } finally {
                        runOnUiThread { processButton.isEnabled = lastVideoUri != null }
                    }
                }.start()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        vhsPreviewView = VhsPreviewView(this)
        status = TextView(this).apply {
            text = "Starting live VHS camera…"
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(8, 8, 8, 8)
        }
        photoButton = Button(this).apply {
            text = "PHOTO"
            setOnClickListener { takePhoto() }
        }
        recordButton = Button(this).apply {
            text = "● REC"
            setOnClickListener { toggleRecording() }
        }
        val flipButton = Button(this).apply {
            text = "FLIP"
            setOnClickListener {
                frontCamera = !frontCamera
                bindCamera()
            }
        }
        flashButton = Button(this).apply {
            text = "FLASH OFF"
            setOnClickListener {
                flashOn = !flashOn
                camera?.cameraControl?.enableTorch(flashOn)
                text = if (flashOn) "FLASH ON" else "FLASH OFF"
            }
        }
        processButton = Button(this).apply {
            text = "PROCESS LAST VIDEO"
            isEnabled = false
            setOnClickListener { exportPicker.launch("TAPE_BREAK_VHS_${timestamp()}.mp4") }
        }
        val backButton = Button(this).apply {
            text = "BACK"
            setOnClickListener { finish() }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(8, 4, 8, 8)
            setBackgroundColor(0xFF101216.toInt())
            addView(status)
            addView(LinearLayout(this@CameraActivity).apply {
                gravity = Gravity.CENTER
                addView(photoButton)
                addView(recordButton)
                addView(flipButton)
            })
            addView(flashButton)
            addView(processButton)
            addView(backButton)
        }
        val previewStack = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(previewView, FrameLayout.LayoutParams(-1, -1))
            addView(vhsPreviewView, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101216.toInt())
            addView(previewStack, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(controls)
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val cameraProvider = provider ?: return
        try {
            imageAnalysis?.clearAnalyzer()
            cameraProvider.unbindAll()
            resetVhsSession = true
            val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA
                else CameraSelector.DEFAULT_BACK_CAMERA
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.SD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)
            imageAnalysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(640, 480))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analysis ->
                    analysis.setAnalyzer(liveExecutor) { image -> processLiveFrame(image) }
                }

            camera = cameraProvider.bindToLifecycle(
                this, selector, preview, imageCapture, videoCapture, imageAnalysis
            )
            camera?.cameraControl?.enableTorch(flashOn && !frontCamera)
            flashButton.isEnabled = !frontCamera && camera?.cameraInfo?.hasFlashUnit() == true
            status.text = if (NativeBridge.isAvailable) {
                "LIVE VHS • initializing physical tape engine…"
            } else {
                "Native VHS engine unavailable."
            }
        } catch (error: Exception) {
            status.text = "Camera unavailable: ${error.message ?: "unknown error"}"
        }
    }

    /**
     * CameraX supplies YUV frames. Convert each frame to the engine's NTSC raster,
     * feed the persistent native session, then show the returned (look-ahead delayed) frame.
     */
    private fun processLiveFrame(proxy: ImageProxy) {
        if (!NativeBridge.isAvailable) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val conversionStart = SystemClock.elapsedRealtimeNanos()
        val rgb = try {
            imageProxyToRgb24(proxy, liveRgbBuffer)
        } catch (error: Exception) {
            proxy.close()
            runOnUiThread { status.text = "Live frame conversion failed: ${error.message}" }
            return
        }
        val conversionNanos = SystemClock.elapsedRealtimeNanos() - conversionStart
        proxy.close()

        try {
            if (resetVhsSession) {
                liveSession?.close()
                liveSession = NativeBridge.createSession()
                resetVhsSession = false
            }
            val nativeStart = SystemClock.elapsedRealtimeNanos()
            val output = liveSession!!.process(rgb, 1, false)
            val nativeNanos = SystemClock.elapsedRealtimeNanos() - nativeStart
            val frameBytes = NativeBridge.WIDTH * NativeBridge.HEIGHT * 3
            if (output.size >= frameBytes) {
                val displayStart = SystemClock.elapsedRealtimeNanos()
                vhsPreviewView.submitFrame(output, output.size - frameBytes, rotation, frontCamera)
                val displayNanos = SystemClock.elapsedRealtimeNanos() - displayStart
                // Keep UI work out of the per-frame hot path. Publish one FPS update per second.
                val now = SystemClock.elapsedRealtime()
                if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
                fpsFrameCount++
                conversionNanosTotal += conversionNanos
                nativeNanosTotal += nativeNanos
                displayNanosTotal += displayNanos
                val elapsed = now - fpsWindowStartMs
                if (elapsed >= 1000L) {
                    val samples = fpsFrameCount.coerceAtLeast(1)
                    val fps = fpsFrameCount * 1000f / elapsed
                    val conversionMs = conversionNanosTotal / samples / 1_000_000f
                    val nativeMs = nativeNanosTotal / samples / 1_000_000f
                    val displayMs = displayNanosTotal / samples / 1_000_000f
                    fpsFrameCount = 0
                    conversionNanosTotal = 0L
                    nativeNanosTotal = 0L
                    displayNanosTotal = 0L
                    fpsWindowStartMs = now
                    runOnUiThread {
                        status.text = "LIVE VHS • ${String.format(Locale.US, "%.1f", fps)} FPS | YUV ${String.format(Locale.US, "%.0f", conversionMs)}ms • VHS ${String.format(Locale.US, "%.0f", nativeMs)}ms • UI ${String.format(Locale.US, "%.0f", displayMs)}ms"
                    }
                }
            }
        } catch (error: Exception) {
            runOnUiThread {
                status.text = "Live VHS failed: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    private fun imageProxyToRgb24(proxy: ImageProxy, out: ByteArray): ByteArray {
        require(proxy.format == ImageFormat.YUV_420_888) { "Camera did not provide YUV_420_888" }
        val width = NativeBridge.WIDTH
        val height = NativeBridge.HEIGHT
        val crop = proxy.cropRect
        val cropLeft = crop.left
        val cropTop = crop.top
        val cropWidth = crop.width()
        val cropHeight = crop.height()
        require(out.size >= width * height * 3) { "RGB staging buffer is too small" }

        // Precompute horizontal sampling offsets only when the camera crop changes.
        // This removes two integer divisions and repeated stride multiplication per pixel.
        if (cropLeft != cachedCropLeft || cropTop != cachedCropTop ||
            cropWidth != cachedCropWidth || cropHeight != cachedCropHeight
        ) {
            for (x in 0 until width) {
                val sourceX = cropLeft + (x.toLong() * cropWidth / width).toInt()
                yXOffsets[x] = sourceX
                chromaXOffsets[x] = sourceX / 2
            }
            cachedCropLeft = cropLeft
            cachedCropTop = cropTop
            cachedCropWidth = cropWidth
            cachedCropHeight = cropHeight
        }

        val yPlane = proxy.planes[0]
        val uPlane = proxy.planes[1]
        val vPlane = proxy.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yPosition = yBuffer.position()
        val uPosition = uBuffer.position()
        val vPosition = vBuffer.position()
        val yRowStride = yPlane.rowStride
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        var dst = 0

        for (row in 0 until height) {
            val sourceY = cropTop + (row.toLong() * cropHeight / height).toInt()
            val yRow = yPosition + sourceY * yRowStride
            val chromaY = sourceY shr 1
            val uRow = uPosition + chromaY * uRowStride
            val vRow = vPosition + chromaY * vRowStride
            // U/V are shared by neighbouring luma pixels. Cache the last chroma
            // sample so scaled output columns that map to the same source chroma
            // coordinate do not perform duplicate ByteBuffer reads.
            var cachedChromaX = -1
            var cachedU = 128
            var cachedV = 128
            for (col in 0 until width) {
                val sourceX = yXOffsets[col]
                val yy = yBuffer.get(yRow + sourceX * yPixelStride).toInt() and 0xff
                val chromaX = chromaXOffsets[col]
                if (chromaX != cachedChromaX) {
                    cachedU = uBuffer.get(uRow + chromaX * uPixelStride).toInt() and 0xff
                    cachedV = vBuffer.get(vRow + chromaX * vPixelStride).toInt() and 0xff
                    cachedChromaX = chromaX
                }
                val c = (yy - 16).coerceAtLeast(0)
                val d = cachedU - 128
                val e = cachedV - 128
                out[dst++] = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255).toByte()
                out[dst++] = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255).toByte()
                out[dst++] = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "TAPE_BREAK_${timestamp()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TAPE-BREAK")
        }
        val options = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).build()
        capture.takePicture(options, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    status.text = "Photo saved. Live VHS preview is active."
                }
                override fun onError(exception: ImageCaptureException) {
                    status.text = "Photo failed: ${exception.message}"
                }
            })
    }

    private fun toggleRecording() {
        val active = recording
        if (active != null) {
            active.stop()
            recordButton.isEnabled = false
            status.text = "Finishing recording…"
            return
        }
        val capture = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "TAPE_BREAK_${timestamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/TAPE-BREAK")
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()
        recording = capture.output.prepareRecording(this, output)
            .start(ContextCompat.getMainExecutor(this)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        recordButton.text = "■ STOP"
                        status.text = "REC • VHS preview active (source recording)"
                    }
                    is VideoRecordEvent.Finalize -> {
                        recording = null
                        recordButton.isEnabled = true
                        recordButton.text = "● REC"
                        if (!event.hasError()) {
                            lastVideoUri = event.outputResults.outputUri
                            processButton.isEnabled = lastVideoUri != null
                            status.text = "Source video saved. Use PROCESS LAST VIDEO for VHS export."
                        } else {
                            status.text = "Recording failed (code ${event.error})."
                        }
                    }
                }
            }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    override fun onDestroy() {
        imageAnalysis?.clearAnalyzer()
        provider?.unbindAll()
        liveExecutor.execute {
            liveSession?.close()
            liveSession = null
        }
        liveExecutor.shutdown()
        super.onDestroy()
    }
}
