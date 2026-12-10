package com.vplyr.pip

object PipGeometry {
    const val MIN_SCALE = 0.75f
    const val CORNER = 10

    data class Insets(val left: Int, val top: Int, val right: Int, val bottom: Int)

    data class UsableRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    fun usableRect(screenW: Int, screenH: Int, insets: Insets, sidePx: Int, topPadPx: Int): UsableRect {
        val left = insets.left + sidePx
        val top = insets.top + topPadPx
        val right = screenW - insets.right - sidePx
        val bottom = screenH - insets.bottom - sidePx
        return UsableRect(left, top, right, bottom)
    }

    fun ratio(w: Int, h: Int): Float = if (w > 0) (h.toFloat() / w.toFloat()) else (9f / 16f)

    fun suggestedWidth(screenW: Int, screenH: Int, r: Float): Int {
        val minDim = minOf(screenW, screenH)
        return (minDim * (if (r >= 1f) 0.35f else 0.6f)).toInt()
    }

    fun suggestedHeight(sw: Int, r: Float): Int = (sw * r).toInt()

    fun maxScale(screenW: Int, screenH: Int, insets: Insets, sw: Int, sh: Int, sidePx: Int, topPadPx: Int): Float {
        val usable = usableRect(screenW, screenH, insets, sidePx, topPadPx)
        val byW = (minOf(screenW, screenH) - 2 * sidePx).toFloat() / sw.coerceAtLeast(1).toFloat()
        val byUsableW = usable.width.toFloat() / sw.coerceAtLeast(1).toFloat()
        val byUsableH = usable.height.toFloat() / sh.coerceAtLeast(1).toFloat()
        return minOf(byW, byUsableW, byUsableH).coerceAtLeast(MIN_SCALE)
    }

    fun snapX(x: Float, w: Int, screenW: Int, sidePx: Int, topPadPx: Int): Float {
        val left = sidePx
        val right = screenW - sidePx - w
        if (right <= left + 2) return (left + right) / 2f
        val center = (sidePx + (screenW - sidePx)) / 2f
        return if (x + w / 2f >= center) right.toFloat() else left.toFloat()
    }

    fun clampY(y: Float, h: Int, screenH: Int, insets: Insets, sidePx: Int, topPadPx: Int): Float {
        val usable = usableRect(0, screenH, insets, sidePx, topPadPx)
        val top = (insets.top + topPadPx).toFloat()
        val bottom = (screenH - insets.bottom - h - sidePx).toFloat()
        return y.coerceIn(top, bottom.coerceAtLeast(top))
    }

    fun flingTargetX(x: Float, vx: Float, w: Int, screenW: Int, sidePx: Int, topPadPx: Int): Float =
        snapX(x + vx / 7f, w, screenW, sidePx, topPadPx)

    fun flingTargetY(y: Float, vy: Float, h: Int, screenH: Int, insets: Insets, sidePx: Int, topPadPx: Int): Float =
        clampY(y + vy / 10f, h, screenH, insets, sidePx, topPadPx)
}
