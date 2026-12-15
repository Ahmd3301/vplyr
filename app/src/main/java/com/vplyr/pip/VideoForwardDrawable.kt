package com.vplyr.pip

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.text.TextPaint
import kotlin.math.max
import kotlin.math.min

/**
 * Port of Telegram's VideoForwardDrawable for PiP player.
 * Shows the animated triple arrow `<<<` or `>>>` and seconds count when double tapped.
 */
class VideoForwardDrawable(context: Context) : Drawable() {

    private val density: Float = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6EAF0.toInt()
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6EAF0.toInt()
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val path1 = Path()
    private var leftSide: Boolean = false
    private var animationProgress: Float = 0f
    private var animating: Boolean = false
    private var lastAnimationTime: Long = 0L

    var onAnimationEnd: (() -> Unit)? = null

    private var timeSeconds: Int = 10
    private var timeStr: String? = null
    private var playScaleFactor: Float = 0.55f

    // Standard triangle points from Telegram: {10, 7, 26, 16, 10, 25}
    private val playPath = intArrayOf(10, 7, 26, 16, 10, 25)

    init {
        path1.reset()
        for (a in 0 until playPath.size / 2) {
            val px = dp(playPath[a * 2].toFloat())
            val py = dp(playPath[a * 2 + 1].toFloat())
            if (a == 0) {
                path1.moveTo(px, py)
            } else {
                path1.lineTo(px, py)
            }
        }
        path1.close()
    }

    fun isAnimating(): Boolean = animating

    fun setLeftSide(left: Boolean) {
        leftSide = left
        startAnimation()
    }

    fun setTime(seconds: Int) {
        timeSeconds = seconds
        timeStr = "$seconds s"
    }

    fun addTime(seconds: Int) {
        timeSeconds += seconds
        timeStr = "$timeSeconds s"
        startAnimation()
    }

    private fun startAnimation() {
        animating = true
        animationProgress = 0f
        lastAnimationTime = System.currentTimeMillis()
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (!animating) return

        val rect: Rect = bounds
        var x = rect.left + (rect.width() - intrinsicWidth) / 2
        val y = rect.top + (rect.height() - intrinsicHeight) / 2

        if (leftSide) {
            x -= rect.width() / 4 - dp(10)
        } else {
            x += rect.width() / 4 + dp(10)
        }

        // Background circular ripple
        canvas.save()
        canvas.clipRect(rect.left, rect.top, rect.right, rect.bottom)

        val alphaRipple: Int = if (animationProgress <= 0.7f) {
            (70 * min(1.0f, animationProgress / 0.3f)).toInt()
        } else {
            (70 * (1.0f - (animationProgress - 0.7f) / 0.3f)).toInt()
        }
        paint.alpha = alphaRipple
        val radius = max(rect.width(), rect.height()) / 2.5f
        canvas.drawCircle(
            (x + radius * (if (leftSide) -0.5f else 0.5f)),
            y.toFloat() + dp(14f),
            radius,
            paint
        )
        canvas.restore()

        // Text (e.g. "10 s")
        timeStr?.let { text ->
            val textAlpha = if (animationProgress <= 0.7f) {
                (255 * min(1.0f, animationProgress / 0.3f)).toInt()
            } else {
                (255 * (1.0f - (animationProgress - 0.7f) / 0.3f)).toInt()
            }
            textPaint.alpha = textAlpha
            val textX = x + intrinsicWidth * (if (leftSide) -0.3f else 0.3f)
            val textY = y + intrinsicHeight + dp(12f)
            canvas.drawText(text, textX, textY, textPaint)
        }

        // Draw three chevron/arrow paths sequenced
        canvas.save()
        canvas.scale(playScaleFactor, playScaleFactor, x.toFloat(), y + intrinsicHeight / 2f)
        if (leftSide) {
            canvas.rotate(180f, x.toFloat(), y + intrinsicHeight / 2f)
        }
        canvas.translate(x.toFloat(), y.toFloat())

        // 1st arrow
        if (animationProgress <= 0.6f) {
            val a = if (animationProgress < 0.3f) {
                min(255, (255 * (animationProgress / 0.2f)).toInt())
            } else {
                (255 * (1.0f - (animationProgress - 0.3f) / 0.3f)).toInt()
            }
            paint.alpha = max(0, min(255, a))
            canvas.drawPath(path1, paint)
        }

        // 2nd arrow
        canvas.translate(dp(14f), 0f)
        if (animationProgress in 0.15f..0.75f) {
            val prog = animationProgress - 0.15f
            val a = if (prog < 0.3f) {
                min(255, (255 * (prog / 0.2f)).toInt())
            } else {
                (255 * (1.0f - (prog - 0.3f) / 0.3f)).toInt()
            }
            paint.alpha = max(0, min(255, a))
            canvas.drawPath(path1, paint)
        }

        // 3rd arrow
        canvas.translate(dp(14f), 0f)
        if (animationProgress in 0.3f..0.95f) {
            val prog = animationProgress - 0.3f
            val a = if (prog < 0.3f) {
                min(255, (255 * (prog / 0.2f)).toInt())
            } else {
                (255 * (1.0f - (prog - 0.3f) / 0.3f)).toInt()
            }
            paint.alpha = max(0, min(255, a))
            canvas.drawPath(path1, paint)
        }
        canvas.restore()

        // Step animation clock
        if (animating) {
            val now = System.currentTimeMillis()
            var dt = (now - lastAnimationTime)
            if (dt > 30) dt = 16
            lastAnimationTime = now

            if (animationProgress < 1.0f) {
                animationProgress += dt / 800.0f  // Telegram: 800ms cycle
                if (animationProgress >= 1.0f) {
                    animationProgress = 0f
                    animating = false
                    timeStr = null
                    onAnimationEnd?.invoke()
                }
                invalidateSelf()
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        textPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = dp(32)
    override fun getIntrinsicHeight(): Int = dp(32)
}
