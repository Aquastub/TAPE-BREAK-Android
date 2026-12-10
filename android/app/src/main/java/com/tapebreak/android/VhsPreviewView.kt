package com.tapebreak.android

import android.content.Context
import android.graphics.PixelFormat
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max

/**
 * Real-time VHS preview. Camera YUV planes are uploaded as three GPU textures;
 * YUV conversion and the live VHS look are performed in a fragment shader.
 * The detailed Rust tape simulator remains responsible for final exports.
 */
internal class VhsPreviewView(context: Context) : GLSurfaceView(context) {
    private val rendererImpl = VhsRenderer()

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        holder.setFormat(PixelFormat.OPAQUE)
        setRenderer(rendererImpl)
        renderMode = RENDERMODE_WHEN_DIRTY
        setZOrderOnTop(false)
        setZOrderMediaOverlay(true)
    }

    fun submitFrame(proxy: ImageProxy, rotation: Int, mirrored: Boolean) {
        val width = proxy.width
        val height = proxy.height
        val crop = proxy.cropRect
        val yPlane = proxy.planes[0]
        val uPlane = proxy.planes[1]
        val vPlane = proxy.planes[2]
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2

        rendererImpl.ensureBuffers(width, height)

        // Fill the back buffers without holding the GL thread's upload lock.
        // The renderer keeps reading the front buffers while this copy runs.
        copyPlane(
            yPlane.buffer, yPlane.rowStride, yPlane.pixelStride,
            rendererImpl.stagingYData, width, height
        )
        copyPlane(
            uPlane.buffer, uPlane.rowStride, uPlane.pixelStride,
            rendererImpl.stagingUData, cw, ch
        )
        copyPlane(
            vPlane.buffer, vPlane.rowStride, vPlane.pixelStride,
            rendererImpl.stagingVData, cw, ch
        )

        synchronized(rendererImpl.frameLock) {
            val oldY = rendererImpl.yData
            rendererImpl.yData = rendererImpl.stagingYData
            rendererImpl.stagingYData = oldY
            val oldU = rendererImpl.uData
            rendererImpl.uData = rendererImpl.stagingUData
            rendererImpl.stagingUData = oldU
            val oldV = rendererImpl.vData
            rendererImpl.vData = rendererImpl.stagingVData
            rendererImpl.stagingVData = oldV
            rendererImpl.cropLeft = crop.left.toFloat() / width
            rendererImpl.cropTop = crop.top.toFloat() / height
            rendererImpl.cropWidth = crop.width().toFloat() / width
            rendererImpl.cropHeight = crop.height().toFloat() / height
            rendererImpl.rotation = ((rotation % 360) + 360) % 360
            rendererImpl.mirror = mirrored
            rendererImpl.frameReady = true
        }
        requestRender()
    }

    fun renderedFrameCount(): Int = rendererImpl.renderedFrames

    private fun copyPlane(
        source: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        destination: ByteArray,
        outputWidth: Int,
        outputHeight: Int
    ) {
        val base = source.position()
        if (pixelStride == 1 && rowStride == outputWidth) {
            val src = source.duplicate()
            src.position(base)
            src.limit(base + outputWidth * outputHeight)
            src.get(destination, 0, outputWidth * outputHeight)
            return
        }
        var dst = 0
        for (row in 0 until outputHeight) {
            val rowStart = base + row * rowStride
            if (pixelStride == 1) {
                val src = source.duplicate()
                src.position(rowStart)
                src.get(destination, dst, outputWidth)
                dst += outputWidth
            } else {
                for (column in 0 until outputWidth) {
                    destination[dst++] = source.get(rowStart + column * pixelStride)
                }
            }
        }
    }

    private class VhsRenderer : GLSurfaceView.Renderer {
        val frameLock = Any()
        var yData = ByteArray(0)
        var uData = ByteArray(0)
        var vData = ByteArray(0)
        var stagingYData = ByteArray(0)
        var stagingUData = ByteArray(0)
        var stagingVData = ByteArray(0)
        var cropLeft = 0f
        var cropTop = 0f
        var cropWidth = 1f
        var cropHeight = 1f
        var rotation = 0
        var mirror = false
        var frameReady = false
        @Volatile var renderedFrames = 0

        private var imageWidth = 0
        private var imageHeight = 0
        private var yUpload: ByteBuffer? = null
        private var uUpload: ByteBuffer? = null
        private var vUpload: ByteBuffer? = null
        private var textures = IntArray(3)
        private var program = 0
        private var viewWidth = 1
        private var viewHeight = 1
        private var texturesAllocated = false
        private var positionHandle = 0
        private var texCoordHandle = 0
        private var cropHandle = 0
        private var rotationHandle = 0
        private var mirrorHandle = 0
        private var timeHandle = 0
        private var resolutionHandle = 0
        private var textureHandles = IntArray(3)
        private val startedAt = SystemClock.elapsedRealtimeNanos()

        private val vertices = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )
        private val vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(vertices).position(0) }

        fun ensureBuffers(width: Int, height: Int) {
            synchronized(frameLock) {
                if (width == imageWidth && height == imageHeight) return
                imageWidth = width
            imageHeight = height
            val cw = (width + 1) / 2
            val ch = (height + 1) / 2
            yData = ByteArray(width * height)
            uData = ByteArray(cw * ch)
            vData = ByteArray(cw * ch)
            stagingYData = ByteArray(width * height)
            stagingUData = ByteArray(cw * ch)
            stagingVData = ByteArray(cw * ch)
            yUpload = ByteBuffer.allocateDirect(yData.size)
            uUpload = ByteBuffer.allocateDirect(uData.size)
            vUpload = ByteBuffer.allocateDirect(vData.size)
                frameReady = false
                texturesAllocated = false
            }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
            cropHandle = GLES20.glGetUniformLocation(program, "uCrop")
            rotationHandle = GLES20.glGetUniformLocation(program, "uRotation")
            mirrorHandle = GLES20.glGetUniformLocation(program, "uMirror")
            timeHandle = GLES20.glGetUniformLocation(program, "uTime")
            resolutionHandle = GLES20.glGetUniformLocation(program, "uResolution")
            textureHandles = intArrayOf(
                GLES20.glGetUniformLocation(program, "uY"),
                GLES20.glGetUniformLocation(program, "uU"),
                GLES20.glGetUniformLocation(program, "uV")
            )
            GLES20.glGenTextures(3, textures, 0)
            for (i in textures.indices) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewWidth = max(1, width)
            viewHeight = max(1, height)
            GLES20.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (program == 0 || imageWidth == 0) return
            if (!texturesAllocated) {
                allocateTexture(0, imageWidth, imageHeight)
                allocateTexture(1, (imageWidth + 1) / 2, (imageHeight + 1) / 2)
                allocateTexture(2, (imageWidth + 1) / 2, (imageHeight + 1) / 2)
                texturesAllocated = true
            }
            var hasFrame = false
            synchronized(frameLock) {
                if (frameReady) {
                    uploadPlane(0, imageWidth, imageHeight, yData, yUpload!!)
                    uploadPlane(1, (imageWidth + 1) / 2, (imageHeight + 1) / 2, uData, uUpload!!)
                    uploadPlane(2, (imageWidth + 1) / 2, (imageHeight + 1) / 2, vData, vUpload!!)
                    frameReady = false
                    hasFrame = true
                }
            }
            if (!hasFrame) return

            GLES20.glUseProgram(program)
            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            vertexBuffer.position(2)
            GLES20.glEnableVertexAttribArray(texCoordHandle)
            GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            for (i in 0..2) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
                GLES20.glUniform1i(textureHandles[i], i)
            }
            GLES20.glUniform4f(cropHandle, cropLeft, cropTop, cropWidth, cropHeight)
            val quarterTurns = when (rotation) {
                90 -> 1f
                180 -> 2f
                270 -> 3f
                else -> 0f
            }
            GLES20.glUniform1f(rotationHandle, quarterTurns)
            GLES20.glUniform1f(mirrorHandle, if (mirror) 1f else 0f)
            GLES20.glUniform1f(timeHandle, (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000_000_000f)
            GLES20.glUniform2f(resolutionHandle, viewWidth.toFloat(), viewHeight.toFloat())
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            renderedFrames++
            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(texCoordHandle)
        }

        private fun uploadPlane(index: Int, width: Int, height: Int, data: ByteArray, buffer: ByteBuffer) {
            buffer.clear()
            buffer.put(data)
            buffer.position(0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + index)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index])
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buffer)
        }

        private fun allocateTexture(index: Int, width: Int, height: Int) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + index)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, width, height, 0,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null)
        }

        private fun createProgram(vertex: String, fragment: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertex)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragment)
            val result = GLES20.glCreateProgram()
            GLES20.glAttachShader(result, vs)
            GLES20.glAttachShader(result, fs)
            GLES20.glLinkProgram(result)
            val status = IntArray(1)
            GLES20.glGetProgramiv(result, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "VHS shader link failed: " + GLES20.glGetProgramInfoLog(result) }
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return result
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "VHS shader compile failed: " + GLES20.glGetShaderInfoLog(shader) }
            return shader
        }

        companion object {
            private const val VERTEX_SHADER = """
                attribute vec2 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = vec4(aPosition, 0.0, 1.0);
                    vTexCoord = aTexCoord;
                }
            """

            private const val FRAGMENT_SHADER = """
                precision highp float;
                varying vec2 vTexCoord;
                uniform sampler2D uY;
                uniform sampler2D uU;
                uniform sampler2D uV;
                uniform vec4 uCrop;
                uniform float uRotation;
                uniform float uMirror;
                uniform float uTime;
                uniform vec2 uResolution;

                float noise(vec2 p) {
                    return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453);
                }

                vec3 yuvToRgb(float y, float u, float v) {
                    float luma = 1.1643 * (y - 0.0625);
                    return clamp(vec3(
                        luma + 1.5958 * v,
                        luma - 0.3917 * u - 0.8129 * v,
                        luma + 2.0172 * u
                    ), 0.0, 1.0);
                }

                void main() {
                    vec2 p = vTexCoord;
                    p = uCrop.xy + p * uCrop.zw;
                    if (uRotation > 0.5 && uRotation < 1.5) p = vec2(p.y, 1.0 - p.x);
                    else if (uRotation > 1.5 && uRotation < 2.5) p = vec2(1.0 - p.x, 1.0 - p.y);
                    else if (uRotation > 2.5) p = vec2(1.0 - p.y, p.x);
                    if (uMirror > 0.5) p.x = 1.0 - p.x;

                    float line = floor(vTexCoord.y * uResolution.y);
                    float jitter = sin(line * 0.17 + uTime * 2.1) * 0.0014;
                    jitter += (noise(vec2(line, floor(uTime * 12.0))) - 0.5) * 0.0012;
                    p.x = clamp(p.x + jitter, 0.001, 0.999);

                    // Reuse the center chroma and offset only luma for color bleed.
                    // Five texture reads instead of nine on the live-preview hot path.
                    float y = texture2D(uY, p).r;
                    float u = texture2D(uU, p).r - 0.5;
                    float v = texture2D(uV, p).r - 0.5;
                    vec3 base = yuvToRgb(y, u, v);
                    float fringe = 1.4 / uResolution.x;
                    float redY = texture2D(uY, clamp(p + vec2(fringe, 0.0), 0.001, 0.999)).r;
                    float blueY = texture2D(uY, clamp(p - vec2(fringe, 0.0), 0.001, 0.999)).r;
                    float red = clamp(1.1643 * (redY - 0.0625) + 1.5958 * v, 0.0, 1.0);
                    float blue = clamp(1.1643 * (blueY - 0.0625) + 2.0172 * u, 0.0, 1.0);
                    vec3 color = vec3(red, base.g, blue);

                    float scan = 0.94 + 0.06 * sin(line * 3.14159265);
                    float grain = (noise(vTexCoord * uResolution + floor(uTime * 24.0)) - 0.5) * 0.025;
                    float tracking = smoothstep(0.0, 0.025, fract(vTexCoord.y * 1.8 + uTime * 0.035));
                    float trackingBand = 1.0 - 0.10 * (1.0 - tracking);
                    color = (color - 0.5) * 1.08 + 0.5;
                    color *= scan * trackingBand;
                    color += grain;
                    gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
                }
            """
        }
    }
}
