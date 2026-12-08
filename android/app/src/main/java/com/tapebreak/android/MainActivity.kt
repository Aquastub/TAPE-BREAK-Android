package com.tapebreak.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var selectedMedia: TextView
    private lateinit var engineStatus: TextView
    private var selectedUri: Uri? = null

    private val openVideo = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            selectedUri = uri
            selectedMedia.text = "Selected: ${uri.lastPathSegment ?: "video"}"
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
                "Native bridge not packaged yet.\nThis build is the Android UI shell only."
            }
            textSize = 13f
            setTextColor(0xFFB0B6C0.toInt())
            setPadding(0, 12, 0, 24)
        }
        val choose = Button(this).apply {
            text = "IMPORT VIDEO"
            setOnClickListener { openVideo.launch(arrayOf("video/*")) }
        }
        val camera = Button(this).apply {
            text = "OPEN CAMERA"
            setOnClickListener {
                val intent = Intent(android.provider.MediaStore.ACTION_VIDEO_CAPTURE)
                if (intent.resolveActivity(packageManager) != null) startActivity(intent)
            }
        }
        val render = Button(this).apply {
            text = "PROCESS VHS"
            isEnabled = false
            setOnClickListener {
                // Enabled only after a streaming native session and media pipeline exist.
            }
        }

        listOf(title, subtitle, selectedMedia, choose, camera, render, engineStatus).forEach {
            root.addView(it, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        setContentView(root)
    }
}
