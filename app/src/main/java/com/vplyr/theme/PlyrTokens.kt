package com.vplyr.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vplyr.main.NightTokens

/**
 * The player and its menus share the main screen's night palette. Every value
 * here is a reference to NightTokens, so there is exactly one palette in the
 * app and a change to it moves the player too.
 *
 * Contrast, measured against the surfaces they sit on:
 *   text  #F1F5F9 on surface #0E151E  ~15:1
 *   muted #8CA0B0 on surface #0E151E   ~7:1
 *   accent #53BBF4 on surface #0E151E  ~8:1
 *   text  #F1F5F9 on pill   #26384C   ~9:1
 * No gradients, no second hue: played ranges and the volume fill use the
 * text colour, matching the controls and the rest of the app; the accent is
 * kept for the radio dot, the active row marker and hover states.
 */
object PlyrColors {
    private val night = NightTokens

    val Main = night.p1
    val VideoBackground = night.bg
    val ControlColor = night.tx
    val ControlsGradientTop = Color.Transparent
    val ControlsGradientBottom = night.bgDim
    val RangeTrack = night.tx.copy(alpha = 0.22f)
    val RangeBuffered = night.tx.copy(alpha = 0.38f)
    val RangePlayed = night.tx
    val RangeThumb = night.tx
    val RangeThumbActiveRing = night.rim
    val MenuBackground = night.card
    val MenuText = night.tx
    val MenuArrow = night.sub
    val MenuBorder = night.bd
    val MenuRadioUnchecked = night.rim
    val MenuRadioChecked = Main
    val MenuRadioDot = night.bg
    val TooltipBackground = night.card
    val TooltipText = night.tx
    val CaptionBackground = night.bgDim
    val CaptionText = night.tx
    val LoadingStripe = night.tx.copy(alpha = 0.35f)

    // Backward-compat aliases used by remaining components
    val Background = VideoBackground
    val TextPrimary = ControlColor
    val TextPrimary90 = night.tx.copy(alpha = 0.9f)
    val TextPrimary60 = night.sub
    val TrackBackground = RangeTrack
    val TrackBuffered = RangeBuffered
    val TrackPlayed = RangePlayed
    val TrackBufferingStripe = LoadingStripe
    val VolumeTrack = RangeTrack
    val VolumeFill = RangePlayed
    val ButtonIdleBackground = Color.Transparent
    val ButtonActiveBackground = night.card
    val TitleBackground = night.card
    val TitleHoverBackground = night.pill
    val ServerToggleBackground = night.card
    val ServerChipBackground = night.card
    val ServerChipActiveBackground = night.pill
    val PlaylistItemBackground = night.card
    val PlaylistItemActiveBackground = night.pill
    val SettingsBackground = MenuBackground
    val SettingsArrow = MenuArrow
    val SettingsRowActive = night.pill
    val ScrubTooltipBackground = night.card
    val ScrubTooltipBorder = night.bd
    val SpinnerTrack = RangeTrack
    val RadioUnselected = MenuRadioUnchecked
    val TooltipBackgroundOld = TooltipBackground
}

object PlyrDimens {
    val CornerRadiusPlaylistItem = 6.dp
    val CornerRadiusTooltip = 6.dp

    val ControlsBarMinHeight = 48.dp
    val ControlsBarPaddingStart = 20.dp
    val ControlsBarPaddingEnd = 20.dp
    val ControlsBarPaddingBottom = 10.dp
    val ControlsItemSpacing = 2.5.dp

    val ButtonSize = 32.dp
    val ButtonIconSize = 18.dp
    val ButtonPadding = 7.dp
    val ButtonCornerRadius = 6.dp

    val SeekbarTouchHeight = 19.dp
    val SeekbarTrackHeight = 5.dp
    val SeekbarTrackRadius = 2.5.dp
    val SeekbarRightMargin = 13.dp
    val SeekbarHandleSize = 13.dp

    val TimeDisplayFontSize = 13.sp
    val TimeDisplayFontSizeNarrow = 11.sp
    val TimeDisplayPaddingH = 5.dp

    val VolumeSliderWidth = 90.dp
    val VolumeSliderMinWidth = 60.dp

    val TitleBottomOffset = 58.dp
    val TitlePaddingStart = 20.dp
    val TitleHeight = 34.dp
    val TitlePaddingH = 14.dp
    val TitlePaddingV = 6.dp
    val TitleFontSize = 15.sp

    val ServerBarTopOffset = 10.dp
    val ServerBarPaddingStart = 20.dp
    val ServerBarPaddingEnd = 10.dp
    val ServerChipGap = 10.dp

    val PlaylistBottomOffset = 108.dp
    val PlaylistPaddingH = 20.dp
    val PlaylistItemGap = 16.dp
    val PlaylistItemFontSize = 14.sp
    val PlaylistItemMinWidth = 170.dp
    val PlaylistItemMaxWidth = 260.dp
    val PlaylistItemWidthFraction = 0.24f
    val PlaylistItemAspectRatio = 16f / 9f

    val SettingsGapFromBar = 58.dp
    val SettingsRowHeight = 31.dp
    val SettingsInnerPadding = 7.dp
    val SettingsRowGap = 2.dp
    val SettingsMinWidth = 110.dp
    val SettingsMaxWidth = 165.dp
    val SettingsFontSize = 13.sp

    val SpinnerSize = 42.dp
    val SpinnerBorder = 3.dp

    val BreakpointNarrow = 650
    val BreakpointVeryNarrow = 500
}
