package com.vplyr.pip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipGeometryTest {

    private val side = 16
    private val topPad = 2
    private val insets3 = PipGeometry.Insets(0, 24, 0, 48)
    private val insetsBtn = PipGeometry.Insets(0, 24, 0, 64)

    @Test
    fun snapX_twoValues() {
        val screenW = 1080
        val pipW = 200
        val values = mutableSetOf<Float>()
        for (x in 0..screenW step 10) {
            values.add(PipGeometry.snapX(x.toFloat(), pipW, screenW, side, topPad))
        }
        assertEquals(2, values.size)
    }

    @Test
    fun snapX_centeredWhenFillsWidth() {
        val screenW = 1080
        val sidePx = 16
        val pipW = screenW - 2 * sidePx // fills usable width
        val result = PipGeometry.snapX(0f, pipW, screenW, sidePx, topPad)
        val expected = (sidePx + (screenW - sidePx) - pipW) / 2f + sidePx / 2f
        // centered: (left+right)/2
        val left = sidePx
        val right = screenW - sidePx - pipW
        assertEquals((left + right) / 2f, result, 0.5f)
    }

    @Test
    fun clampY_bounds() {
        val screenH = 2400
        val pipH = 150
        val top = PipGeometry.clampY(-100f, pipH, screenH, insets3, side, topPad)
        val bottom = PipGeometry.clampY(10000f, pipH, screenH, insets3, side, topPad)
        val usable = PipGeometry.usableRect(1080, screenH, insets3, side, topPad)
        assertEquals(usable.top.toFloat(), top, 0.01f)
        assertEquals((screenH - insets3.bottom - pipH - side).toFloat(), bottom, 0.01f)
    }

    @Test
    fun maxScale() {
        val screenW = 1080; val screenH = 2400
        val insets = insets3
        val r = PipGeometry.ratio(1920, 1080)
        val sw = PipGeometry.suggestedWidth(screenW, screenH, r)
        val sh = PipGeometry.suggestedHeight(sw, r)
        val maxS = PipGeometry.maxScale(screenW, screenH, insets, sw, sh, side, topPad)
        assertTrue(maxS >= PipGeometry.MIN_SCALE)
    }

    @Test
    fun flingTargets() {
        val screenW = 1080; val screenH = 2400
        val insets = insets3
        val pipW = 200; val pipH = 150
        val x = 100f; val y = 200f
        val vx = 500f; val vy = -300f
        assertEquals(PipGeometry.snapX(x + vx / 7f, pipW, screenW, side, topPad), PipGeometry.flingTargetX(x, vx, pipW, screenW, side, topPad), 0.01f)
        assertEquals(PipGeometry.clampY(y + vy / 10f, pipH, screenH, insets, side, topPad), PipGeometry.flingTargetY(y, vy, pipH, screenH, insets, side, topPad), 0.01f)
    }
}
