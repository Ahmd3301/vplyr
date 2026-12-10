package com.vplyr.pip

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import androidx.media3.common.C

class VideoProgressView(context: Context) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26FFFFFF
        style = Paint.Style.FILL
    }
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x52FFFFFF
        style = Paint.Style.FILL
    }
    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3FFFFFF.toInt()
        style = Paint.Style.FILL
    }

    private var videoProgress = 0f
    private var bufferProgress = 0f
    private var isLive = false

    private val trackHeight = dp(3f)
    private val cornerRadius = dp(1.5f)

    fun setProgress(progress: Float, buffer: Float) {
        this.videoProgress = progress.coerceIn(0f, 1f)
        this.bufferProgress = buffer.coerceIn(0f, 1f)
        invalidate()
    }

    fun setLive(isLive: Boolean) {
        if (this.isLive == isLive) return
        this.isLive = isLive
        visibility = if (isLive) View.GONE else View.VISIBLE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (isLive) return
        val w = width.toFloat()
        val h = height.toFloat()
        val left = dp(0f)
        val right = w
        val available = (right - left).coerceAtLeast(0f)
        if (available <= 0) return

        val trackTop = (h - trackHeight) / 2f
        val trackBottom = trackTop + trackHeight
        val trackRect = RectF(left, trackTop, right, trackBottom)

        // 1. remaining/track (full width, 15% white)
        canvas.drawRoundRect(trackRect, cornerRadius, cornerRadius, trackPaint)

        // 2. buffered (32% white)
        if (bufferProgress > 0) {
            val bufRect = RectF(left, trackTop, left + available * bufferProgress, trackBottom)
            canvas.drawRoundRect(bufRect, cornerRadius, cornerRadius, bufferPaint)
        }

        // 3. played (70% white)
        if (videoProgress > 0) {
            val playedRect = RectF(left, trackTop, left + available * videoProgress, trackBottom)
            canvas.drawRoundRect(playedRect, cornerRadius, cornerRadius, playedPaint)
        }
    }

    private fun dp(v: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    }
}
