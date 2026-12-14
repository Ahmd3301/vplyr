package com.vplyr.main

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Design tokens taken straight from the reference HTML: the same palette, the
 * same 8dp unit, the same four easings. Night is the base; [day] is the
 * `html.day` override.
 */
data class Tokens(
    val day: Boolean,
    val bg: Color,
    val scrim: Color,
    val card: Color,
    val surf: Color,
    val pill: Color,
    val bd: Color,
    val rim: Color,
    val tx: Color,
    val sub: Color,
    val tab: Color,
    val p1: Color,
    val err: Color,
    val hv: Color,
    val sh: Color,
    val bgDim: Color,
    val gapBg: Color,
)

val NightTokens = Tokens(
    day = false,
    bg = Color(0xFF080D14),
    scrim = Color(0xFF080D14),
    card = Color(0xFF111923),
    surf = Color(0xEB0E151E),
    pill = Color(0xD126384C),
    bd = Color(0x1AFFFFFF),
    rim = Color(0x0FFFFFFF),
    tx = Color(0xFFF1F5F9),
    sub = Color(0xFF8CA0B0),
    tab = Color(0xFF889BAB),
    p1 = Color(0xFF53BBF4),
    err = Color(0xFFE08B8B),
    hv = Color(0x0DFFFFFF),
    sh = Color(0x8C000000),
    bgDim = Color(0x8C04070B),
    gapBg = Color(0x5226384C),
)

val DayTokens = Tokens(
    day = true,
    bg = Color(0xFFEEF3F8),
    scrim = Color(0xFFEEF3F8),
    card = Color(0xFFFFFFFF),
    surf = Color(0xEBFFFFFF),
    pill = Color(0x240284C7),
    bd = Color(0x1C0F172A),
    rim = Color(0xD9FFFFFF),
    tx = Color(0xFF0F172A),
    sub = Color(0xFF475569),
    tab = Color(0xFF64748B),
    p1 = Color(0xFF0284C7),
    err = Color(0xFFDC2626),
    hv = Color(0x0F0F172A),
    sh = Color(0x1F0F172A),
    bgDim = Color(0x470F172A),
    gapBg = Color(0x140F172A),
)

/** --e: cubic-bezier(.22,1,.36,1) - standard */
val EaseOutStrong = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

/** --sp: cubic-bezier(.22,1.26,.36,1) - springy, overshoots */
val EaseSpring = CubicBezierEasing(0.22f, 1.26f, 0.36f, 1f)

/** --pg: cubic-bezier(.22,1.12,.36,1) - pager */
val EasePager = CubicBezierEasing(0.22f, 1.12f, 0.36f, 1f)

/** --o: cubic-bezier(.4,0,.2,1) - standard material */
val EaseStandard = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)

object Dimens {
    /** --gap */
    val gap = 8.dp
    val cardRadius = 16.dp
    val pillHeight = 40.dp
    val tabBarHeight = 34.dp
    val rowMinHeight = 48.dp
    val buttonRadius = 12.dp
    val headerTop = 14.dp
    /** .shell/.hdr max-width */
    val shellMaxWidth = 452.dp
    /** .pill/.sbar border-radius (half of the 40dp height) */
    val pillRadius = 20.dp
    /** .sub-bar border-radius (half of the 34dp height) */
    val tabBarRadius = 17.dp
    /** .menu border-radius */
    val menuRadius = 20.dp
}

val LocalTokens = staticCompositionLocalOf { NightTokens }
