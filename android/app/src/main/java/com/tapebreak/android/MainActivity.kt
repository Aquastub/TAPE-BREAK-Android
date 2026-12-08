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

    @Suppress("DEPRECATION")
    private fun chooseVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_VIDEO)
    }

    @Deprecated("Legacy result callback retained to avoid adding an AndroidX Activity dependency to the shell.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VIDEO && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // Some document providers grant only a temporary read permission.
            }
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
            setOnClickListener { chooseVideo() }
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
        }

        listOf(title, subtitle, selectedMedia, choose, camera, render, engineStatus).forEach {
            root.addView(it, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        setContentView(root)
    }

    companion object {
        private const val REQUEST_VIDEO = 4101
    }
}
