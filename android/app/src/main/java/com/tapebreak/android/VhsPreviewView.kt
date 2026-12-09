package com.tapebreak.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Displays native VHS frames. The bitmap and pixel staging array are reused
 * so rendering does not allocate a full-frame IntArray on every camera callback.
 */
internal class VhsPreviewView(context: Context) : View(context) {
    private val frameLock = Any()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pixelBuffer = IntArray(NativeBridge.WIDTH * NativeBridge.HEIGHT)
    private var bitmap: Bitmap? = null
    @Volatile private var rotationDegrees = 0
    @Volatile private var mirror = false

    init {
        setBackgroundColor(Color.BLACK)
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
    }

    fun submitFrame(rgb24: ByteArray, offset: Int, rotation: Int, mirrored: Boolean) {
        val width = NativeBridge.WIDTH
        val height = NativeBridge.HEIGHT
        val expected = width * height * 3
        if (offset < 0 || offset + expected > rgb24.size) return

        synchronized(frameLock) {
            var src = offset
            for (i in pixelBuffer.indices) {
                val r = rgb24[src++].toInt() and 0xff
                val g = rgb24[src++].toInt() and 0xff
                val b = rgb24[src++].toInt() and 0xff
                pixelBuffer[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }

            var target = bitmap
            if (target == null || target.width != width || target.height != height) {
                target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap = target
            }
            target.setPixels(pixelBuffer, 0, width, 0, 0, width, height)
            rotationDegrees = ((rotation % 360) + 360) % 360
            mirror = mirrored
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        synchronized(frameLock) {
            val frame = bitmap ?: return
            val rotation = rotationDegrees
            val centerX = width / 2f
            val centerY = height / 2f
            val quarterTurn = rotation == 90 || rotation == 270
            val drawWidth = if (quarterTurn) height.toFloat() else width.toFloat()
            val drawHeight = if (quarterTurn) width.toFloat() else height.toFloat()
            val scale = maxOf(width / drawWidth, height / drawHeight)
            val scaledWidth = drawWidth * scale
            val scaledHeight = drawHeight * scale

            canvas.save()
            canvas.rotate(rotation.toFloat(), centerX, centerY)
            if (mirror) canvas.scale(-1f, 1f, centerX, centerY)
            val destination = RectF(
                centerX - scaledWidth / 2f,
                centerY - scaledHeight / 2f,
                centerX + scaledWidth / 2f,
                centerY + scaledHeight / 2f
            )
            canvas.drawBitmap(frame, null, destination, paint)
            canvas.restore()
        }
    }
}
