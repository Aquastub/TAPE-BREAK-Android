package com.tapebreak.android

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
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
    private var fpsLastRenderedFrames = 0
    private var uploadSampleCount = 0
    private var conversionNanosTotal = 0L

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
            status.text = "LIVE VHS GPU • initializing shader preview…"
        } catch (error: Exception) {
            status.text = "Camera unavailable: ${error.message ?: "unknown error"}"
        }
    }

    /**
     * CameraX YUV planes are copied into reusable staging arrays. The GPU
     * fragment shader performs YUV conversion and the real-time VHS treatment.
     */
    private fun processLiveFrame(proxy: ImageProxy) {
        val rotation = proxy.imageInfo.rotationDegrees
        val uploadStart = SystemClock.elapsedRealtimeNanos()
        try {
            vhsPreviewView.submitFrame(proxy, rotation, frontCamera)
        } catch (error: Exception) {
            runOnUiThread {
                status.text = "Live GPU preview failed: ${error.message ?: error.javaClass.simpleName}"
            }
        } finally {
            proxy.close()
        }
        val uploadNanos = SystemClock.elapsedRealtimeNanos() - uploadStart

        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = now
            fpsLastRenderedFrames = vhsPreviewView.renderedFrameCount()
        }
        uploadSampleCount++
        conversionNanosTotal += uploadNanos
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1000L) {
            val samples = uploadSampleCount.coerceAtLeast(1)
            val rendered = vhsPreviewView.renderedFrameCount()
            val fps = (rendered - fpsLastRenderedFrames).coerceAtLeast(0) * 1000f / elapsed
            val uploadMs = conversionNanosTotal / samples / 1_000_000f
            uploadSampleCount = 0
            fpsLastRenderedFrames = rendered
            conversionNanosTotal = 0L
            fpsWindowStartMs = now
            runOnUiThread {
                status.text = "LIVE VHS GPU • ${String.format(Locale.US, "%.1f", fps)} FPS | Upload ${String.format(Locale.US, "%.1f", uploadMs)}ms"
            }
        }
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
        liveExecutor.shutdown()
        super.onDestroy()
    }
}
