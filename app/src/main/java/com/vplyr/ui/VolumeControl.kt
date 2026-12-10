package com.vplyr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.vplyr.R
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens
import kotlin.math.roundToInt

@Composable
fun VolumeControl(
    volume: Float,
    isMuted: Boolean,
    showSlider: Boolean,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onActivate: () -> Unit = {},
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlyrIconButton(
            icon = painterResource(
                if (isMuted) R.drawable.ic_muted else R.drawable.ic_volume,
            ),
            contentDescription = stringResource(
                if (isMuted) R.string.cd_unmute else R.string.cd_mute,
            ),
            onClick = onToggleMute,
            selected = selected,
            onActivate = onActivate,
        )

        if (showSlider) {
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.width(5.dp))
            VolumeSlider(
                value = if (isMuted) 0f else volume,
                onValueChange = onVolumeChange,
            )
        }
    }
}

@Composable
private fun VolumeSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
) {
    val density = LocalDensity.current
    val sliderWidthPx = with(density) { PlyrDimens.VolumeSliderWidth.toPx() }
    val trackHeightPx = with(density) { PlyrDimens.SeekbarTrackHeight.toPx() }
    val handleSizePx = with(density) { PlyrDimens.SeekbarHandleSize.toPx() }
    val fraction = value.coerceIn(0f, 1f)
    val handleRadiusPx = handleSizePx / 2f
    val handleCenterX = handleRadiusPx + (sliderWidthPx - handleSizePx).coerceAtLeast(0f) * fraction
    val handleX = handleCenterX - handleRadiusPx

    Box(
        modifier = Modifier
            .width(PlyrDimens.VolumeSliderWidth)
            .height(PlyrDimens.SeekbarTouchHeight)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onValueChange((offset.x / sliderWidthPx).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    onValueChange((change.position.x / sliderWidthPx).coerceIn(0f, 1f))
                }
            },
    ) {
        Canvas(
            modifier = Modifier
                .width(PlyrDimens.VolumeSliderWidth)
                .height(PlyrDimens.SeekbarTouchHeight)
                .align(Alignment.Center),
        ) {
            val top = (size.height - trackHeightPx) / 2f
            val radius = PlyrDimens.SeekbarTrackRadius.toPx()
            drawRoundRect(
                color = PlyrColors.VolumeTrack,
                topLeft = Offset(0f, top),
                size = Size(size.width, trackHeightPx),
                cornerRadius = CornerRadius(radius, radius),
            )
            if (fraction > 0f) {
                drawRoundRect(
                    color = PlyrColors.VolumeFill,
                    topLeft = Offset(0f, top),
                    size = Size(handleCenterX.coerceIn(0f, size.width), trackHeightPx),
                    cornerRadius = CornerRadius(radius, radius),
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset { IntOffset(handleX.roundToInt(), 0) }
                .shadow(4.dp, RoundedCornerShape(50))
                .size(PlyrDimens.SeekbarHandleSize)
                .clip(RoundedCornerShape(50))
                .background(PlyrColors.TextPrimary),
        )
    }
}
