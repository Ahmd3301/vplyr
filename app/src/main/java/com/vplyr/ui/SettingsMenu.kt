package com.vplyr.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vplyr.R
import com.vplyr.player.AudioTrackOption
import com.vplyr.player.CaptionTrackOption
import com.vplyr.player.QualityOption
import com.vplyr.player.SettingsPanel
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens

private val speedOptions = listOf(
    0.5f to "0.5×",
    0.75f to "0.75×",
    1f to "Normal",
    1.25f to "1.25×",
    1.5f to "1.5×",
    1.75f to "1.75×",
    2f to "2×",
)

@Composable
fun SettingsMenu(
    visible: Boolean,
    panel: SettingsPanel,
    qualityOptions: List<QualityOption>,
    selectedQuality: String,
    selectedSpeedLabel: String,
    captionOptions: List<CaptionTrackOption>,
    selectedCaption: String,
    audioOptions: List<AudioTrackOption>,
    selectedAudio: String,
    onPanelChange: (SettingsPanel) -> Unit,
    onQualitySelect: (QualityOption) -> Unit,
    onSpeedSelect: (Float, String) -> Unit,
    onCaptionsSelect: (CaptionTrackOption) -> Unit,
    onAudioSelect: (AudioTrackOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(200)) + slideInVertically(
            initialOffsetY = { 6 },
            animationSpec = tween(200),
        ),
        exit = fadeOut(animationSpec = tween(200)) + slideOutVertically(
            targetOffsetY = { 6 },
            animationSpec = tween(200),
        ),
        modifier = modifier,
    ) {
        Box {
            // Main popup container — w.html: background rgba(255,255,255,0.12), radius 8px, NO border
            Box(
                modifier = Modifier
                    .width(IntrinsicSize.Max)
                    .widthIn(min = PlyrDimens.SettingsMinWidth)
                    .clip(RoundedCornerShape(8.dp))
                    .background(PlyrColors.SettingsBackground),
            ) {
                Column(
                    modifier = Modifier
                        .width(IntrinsicSize.Max)
                        .animateContentSize(animationSpec = tween(350, easing = FastOutSlowInEasing))
                        .padding(PlyrDimens.SettingsInnerPadding),
                ) {
                    when (panel) {
                        SettingsPanel.Home -> {
                            SettingsNavRow(
                                label = stringResource(R.string.quality),
                                value = selectedQuality,
                                onClick = { onPanelChange(SettingsPanel.Quality) },
                            )
                            Spacer(modifier = Modifier.height(PlyrDimens.SettingsRowGap))
                            SettingsNavRow(
                                label = stringResource(R.string.speed),
                                value = selectedSpeedLabel,
                                onClick = { onPanelChange(SettingsPanel.Speed) },
                            )
                            if (captionOptions.any { !it.isOff }) {
                                Spacer(modifier = Modifier.height(PlyrDimens.SettingsRowGap))
                                SettingsNavRow(
                                    label = stringResource(R.string.captions),
                                    value = selectedCaption,
                                    onClick = { onPanelChange(SettingsPanel.Captions) },
                                )
                            }
                            if (audioOptions.size > 1) {
                                Spacer(modifier = Modifier.height(PlyrDimens.SettingsRowGap))
                                SettingsNavRow(
                                    label = stringResource(R.string.audio),
                                    value = selectedAudio,
                                    onClick = { onPanelChange(SettingsPanel.Audio) },
                                )
                            }
                        }

                        SettingsPanel.Quality -> {
                            SettingsBackRow(onClick = { onPanelChange(SettingsPanel.Home) })
                            // w.html .sub-divider: height 1px, rgba(255,255,255,0.1), margin 4px 0
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PlyrColors.SettingsRowActive),
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            qualityOptions.forEach { option ->
                                SettingsRadioRow(
                                    label = option.label,
                                    selected = option.label == selectedQuality,
                                    enabled = option.selectable,
                                    onClick = { onQualitySelect(option) },
                                )
                            }
                        }

                        SettingsPanel.Speed -> {
                            SettingsBackRow(onClick = { onPanelChange(SettingsPanel.Home) })
                            // w.html .sub-divider: height 1px, rgba(255,255,255,0.1), margin 4px 0
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PlyrColors.SettingsRowActive),
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            speedOptions.forEach { (speed, label) ->
                                SettingsRadioRow(
                                    label = label,
                                    selected = label == selectedSpeedLabel,
                                    enabled = true,
                                    onClick = { onSpeedSelect(speed, label) },
                                )
                            }
                        }

                        SettingsPanel.Captions -> {
                            SettingsBackRow(onClick = { onPanelChange(SettingsPanel.Home) })
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PlyrColors.SettingsRowActive),
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            captionOptions.forEach { option ->
                                SettingsRadioRow(
                                    label = option.label,
                                    selected = option.label == selectedCaption,
                                    enabled = true,
                                    onClick = { onCaptionsSelect(option) },
                                )
                            }
                        }

                        SettingsPanel.Audio -> {
                            SettingsBackRow(onClick = { onPanelChange(SettingsPanel.Home) })
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PlyrColors.SettingsRowActive),
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            audioOptions.forEach { option ->
                                SettingsRadioRow(
                                    label = option.label,
                                    selected = option.label == selectedAudio,
                                    enabled = true,
                                    onClick = { onAudioSelect(option) },
                                )
                            }
                        }
                    }
                }
            }

            // Arrow tail — w.html .menu-wrap::after: right 12px, border 5px, border-top-color rgba(255,255,255,0.25)
            Canvas(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp)
                    .offset(y = 5.dp)
                    .size(10.dp, 5.dp),
            ) {
                val path = Path().apply {
                    moveTo(0f, 0f)
                    lineTo(size.width, 0f)
                    lineTo(size.width / 2f, size.height)
                    close()
                }
                drawPath(path = path, color = PlyrColors.SettingsBackground)
            }
        }
    }
}

// w.html .menu-row--forward: padding-right 28px, arrow at right 6.5px (4px border-left triangle)
@Composable
private fun SettingsNavRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(min = PlyrDimens.SettingsMinWidth)
            .height(PlyrDimens.SettingsRowHeight)
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(start = 10.5.dp, end = 28.dp, top = 4.67.dp, bottom = 4.67.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = PlyrColors.TextPrimary,
                fontSize = PlyrDimens.SettingsFontSize,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = value,
                color = PlyrColors.TextPrimary.copy(alpha = 0.5f),
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                modifier = Modifier.padding(start = 20.dp),
            )
        }
        // w.html .menu-row--forward::after: 4px border-left triangle at right 6.5px
        Canvas(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 6.5.dp)
                .size(4.dp, 8.dp),
        ) {
            val path = Path().apply {
                moveTo(0f, 0f)
                lineTo(size.width, size.height / 2f)
                lineTo(0f, size.height)
                close()
            }
            drawPath(path = path, color = PlyrColors.MenuArrow)
        }
    }
}

// w.html .sub-row--back: padding-left 28px, arrow at left 6.5px (4px border-right triangle)
@Composable
private fun SettingsBackRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(min = PlyrDimens.SettingsMinWidth)
            .height(PlyrDimens.SettingsRowHeight)
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(start = 10.5.dp, end = 10.5.dp, top = 4.67.dp, bottom = 4.67.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // w.html .sub-row--back::after: 4px border-right triangle at left 6.5px
        Canvas(modifier = Modifier.size(4.dp, 8.dp)) {
            val path = Path().apply {
                moveTo(size.width, 0f)
                lineTo(0f, size.height / 2f)
                lineTo(size.width, size.height)
                close()
            }
            drawPath(path = path, color = PlyrColors.MenuArrow)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.back),
            color = PlyrColors.TextPrimary.copy(alpha = 0.7f),
            fontSize = PlyrDimens.SettingsFontSize,
        )
    }
}

// w.html .sub-row--radio: unselected = rgba(255,255,255,0.15) filled circle, active = solid #fff circle
@Composable
private fun SettingsRadioRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(min = PlyrDimens.SettingsMinWidth)
            .height(PlyrDimens.SettingsRowHeight)
            .clip(RoundedCornerShape(4.dp))
            .then(
                if (enabled) Modifier.clickable(onClick = onClick) else Modifier,
            )
            .then(
                if (selected) Modifier.background(PlyrColors.SettingsRowActive) else Modifier,
            )
            .padding(start = 7.dp, end = 10.5.dp, top = 4.67.dp, bottom = 4.67.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioIndicator(selected = selected)
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = label,
            color = if (enabled) PlyrColors.TextPrimary else PlyrColors.TextPrimary60,
            fontSize = PlyrDimens.SettingsFontSize,
        )
    }
}

// w.html radio: unselected = rgba(255,255,255,0.15) solid circle, active = #fff solid circle (NO border, NO inner dot)
@Composable
private fun RadioIndicator(selected: Boolean) {
    Box(
        modifier = Modifier
            .size(14.dp)
            .clip(CircleShape)
            .background(
                color = if (selected) PlyrColors.TextPrimary else PlyrColors.MenuRadioUnchecked,
            ),
    )
}
