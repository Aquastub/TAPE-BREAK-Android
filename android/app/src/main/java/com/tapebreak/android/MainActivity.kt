package com.tapebreak.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var selectedMedia: TextView
    private lateinit var engineStatus: TextView
    private lateinit var progress: ProgressBar
    private lateinit var render: Button
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var selectedUri: Uri? = null
    private var isProcessing = false

    @Suppress("DEPRECATION")
    private fun chooseVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_VIDEO)
    }

    private fun chooseOutput() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/mp4"
            putExtra(Intent.EXTRA_TITLE, "TAPE_BREAK_export.mp4")
        }
        startActivityForResult(intent, REQUEST_OUTPUT)
    }

    @Deprecated("Uses platform document intents; no AndroidX Activity dependency is required.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_VIDEO -> {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // A provider may grant a temporary permission only.
                }
                selectedUri = uri
                selectedMedia.text = "Selected: ${uri.lastPathSegment ?: "video"}"
                render.isEnabled = NativeBridge.isAvailable && !isProcessing
            }
            REQUEST_OUTPUT -> startProcessing(uri)
        }
    }

    private fun startProcessing(output: Uri) {
        val input = selectedUri ?: return
        if (!NativeBridge.isAvailable || isProcessing) return
        isProcessing = true
        render.isEnabled = false
        progress.visibility = ProgressBar.VISIBLE
        progress.progress = 0
        engineStatus.text = "Preparing video pipeline…"
        worker.execute {
            try {
                MediaCodecVhsProcessor(
                    context = this,
                    onProgress = { value ->
                        mainHandler.post { progress.progress = (value * 100).toInt() }
                    }
                ).process(input, output)
                mainHandler.post {
                    engineStatus.text = "Export complete. Video-only MP4 saved."
                }
            } catch (error: Exception) {
                mainHandler.post {
                    engineStatus.text = "Export failed: ${error.message ?: error.javaClass.simpleName}"
                }
            } finally {
                mainHandler.post {
                    isProcessing = false
                    progress.visibility = ProgressBar.GONE
                    render.isEnabled = selectedUri != null && NativeBridge.isAvailable
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 28)
            setBackgroundColor(0xFF101216.toInt())
        }
        val title = TextView(this).apply {
            text = "TAPE//BREAK"
            textSize = 28f
            setTextColor(0xFFF4F4F4.toInt())
        }
        val subtitle = TextView(this).apply {
            text = "PHYSICAL VHS SIMULATION"
            textSize = 12f
            setTextColor(0xFFB0B6C0.toInt())
        }
        selectedMedia = TextView(this).apply {
            text = "No video selected"
            textSize = 14f
            setTextColor(0xFFE0E0E0.toInt())
            setPadding(0, 28, 0, 20)
        }
        engineStatus = TextView(this).apply {
            text = if (NativeBridge.isAvailable) {
                "Native bridge loaded\n${NativeBridge.engineInfo}"
            } else {
                "Native bridge not packaged yet. Build the ARM64 native library first."
            }
            textSize = 13f
            setTextColor(0xFFB0B6C0.toInt())
            setPadding(0, 12, 0, 24)
        }
        val choose = Button(this).apply {
            text = "IMPORT VIDEO"
            setOnClickListener { chooseVideo() }
        }
        val camera = Button(this).apply {
            text = "OPEN CAMERA"
            setOnClickListener {
                val intent = Intent(android.provider.MediaStore.ACTION_VIDEO_CAPTURE)
                if (intent.resolveActivity(packageManager) != null) startActivity(intent)
            }
        }
        render = Button(this).apply {
            text = "PROCESS VHS"
            isEnabled = NativeBridge.isAvailable
            setOnClickListener { chooseOutput() }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = ProgressBar.GONE
        }
        val note = TextView(this).apply {
            text = "First export milestone: video only. Audio passthrough and rotation handling are not included yet."
            textSize = 11f
            setTextColor(0xFFB0B6C0.toInt())
            setPadding(0, 16, 0, 0)
        }

        listOf(title, subtitle, selectedMedia, choose, camera, render, progress, engineStatus, note).forEach {
            root.addView(it, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        setContentView(root)
        render.isEnabled = NativeBridge.isAvailable && selectedUri != null
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_VIDEO = 4101
        private const val REQUEST_OUTPUT = 4102
    }
}
