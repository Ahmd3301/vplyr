package com.vplyr.pip

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator


class PipSpinnerView(context: Context) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(3f)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.parseColor("#00B2FF")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(3f)
    }

    private var rotation = 0f
    private var animator: ValueAnimator? = null

    private val sizeDp = 42f

    init {
        // Start hidden: only actual buffering may show the spinner.
        // (Default VISIBLE + no initial state sync left it spinning
        // forever when PiP opened while already playing.)
        visibility = View.GONE
        val s = dp(sizeDp).toInt()
        minimumWidth = s
        minimumHeight = s
    }

    fun setVisible(visible: Boolean) {
        if (visible) {
            if (visibility != View.VISIBLE) {
                visibility = View.VISIBLE
                startAnim()
            }
        } else {
            if (visibility == View.VISIBLE) {
                visibility = View.GONE
                stopAnim()
            }
        }
    }

    private fun startAnim() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 750
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { rotation = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun stopAnim() {
        animator?.cancel()
        animator = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == View.VISIBLE) startAnim()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopAnim()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) / 2f) - dp(3f)
        canvas.save()
        canvas.rotate(rotation, cx, cy)
        // full circle track
        canvas.drawCircle(cx, cy, r, trackPaint)
        // 90-degree arc
        val rect = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(rect, -90f, 90f, false, arcPaint)
        canvas.restore()
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

}
