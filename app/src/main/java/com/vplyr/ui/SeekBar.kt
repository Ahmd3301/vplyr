package com.vplyr.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens
import kotlin.math.roundToInt

fun formatTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%d:%02d", minutes, seconds)
    }
}

@Composable
fun PlyrSeekBar(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    isBuffering: Boolean,
    onSeek: (Long) -> Unit,
    onInteraction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var isDragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(0L) }
    var tooltipWidthPx by remember { mutableIntStateOf(0) }

    val displayPosition = if (isDragging) dragPositionMs else positionMs
    val fraction = if (durationMs > 0) (displayPosition.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val bufferedFraction = if (durationMs > 0) (bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    val stripeTransition = rememberInfiniteTransition(label = "bufferStripe")
    val stripeOffset by stripeTransition.animateFloat(
        initialValue = 0f,
        targetValue = 25f,
        animationSpec = infiniteRepeatable(
            animation = tween(800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "stripeOffset",
    )

    BoxWithConstraints(
        modifier = modifier
            .height(PlyrDimens.SeekbarTouchHeight),
    ) {
        val trackWidthPx = with(density) { maxWidth.toPx() }
        val trackHeightPx = with(density) { PlyrDimens.SeekbarTrackHeight.toPx() }
        val handleSizePx = with(density) { PlyrDimens.SeekbarHandleSize.toPx() }
        val handleRadiusPx = handleSizePx / 2f
        val playableWidthPx = (trackWidthPx - handleSizePx).coerceAtLeast(0f)
        val handleCenterX = handleRadiusPx + playableWidthPx * fraction
        val bufferedEndX = handleRadiusPx + playableWidthPx * bufferedFraction

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(PlyrDimens.SeekbarTouchHeight)
                .pointerInput(durationMs) {
                    detectTapGestures { offset ->
                        if (durationMs <= 0) return@detectTapGestures
                        val f = (offset.x / trackWidthPx).coerceIn(0f, 1f)
                        onSeek((durationMs * f).toLong())
                        onInteraction()
                    }
                }
                .pointerInput(durationMs) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            isDragging = true
                            val f = (offset.x / trackWidthPx).coerceIn(0f, 1f)
                            dragPositionMs = (durationMs * f).toLong()
                            onInteraction()
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val f = (change.position.x / trackWidthPx).coerceIn(0f, 1f)
                            dragPositionMs = (durationMs * f).toLong()
                            onInteraction()
                        },
                        onDragEnd = {
                            onSeek(dragPositionMs)
                            isDragging = false
                            onInteraction()
                        },
                        onDragCancel = {
                            isDragging = false
                        },
                    )
                },
        ) {
            Canvas(
                modifier = Modifier.fillMaxSize(),
            ) {
                val top = (size.height - trackHeightPx) / 2f
                val radius = PlyrDimens.SeekbarTrackRadius.toPx()

                drawRoundRect(
                    color = PlyrColors.TrackBackground,
                    topLeft = Offset(0f, top),
                    size = Size(size.width, trackHeightPx),
                    cornerRadius = CornerRadius(radius, radius),
                )

                if (bufferedFraction > 0f) {
                    drawRoundRect(
                        color = PlyrColors.TrackBuffered,
                        topLeft = Offset(0f, top),
                        size = Size(bufferedEndX.coerceIn(0f, size.width), trackHeightPx),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                }

                if (isBuffering && fraction < 1f) {
                    val unplayedStart = handleCenterX.coerceIn(0f, size.width)
                    val unplayedWidth = size.width - unplayedStart
                    if (unplayedWidth > 0f) {
                        val stripeWidth = 25f
                        clipRect(left = unplayedStart, top = top, right = size.width, bottom = top + trackHeightPx) {
                            drawRoundRect(
                                brush = Brush.linearGradient(
                                    colorStops = arrayOf(
                                        0.00f to PlyrColors.TrackBufferingStripe,
                                        0.25f to PlyrColors.TrackBufferingStripe,
                                        0.25f to androidx.compose.ui.graphics.Color.Transparent,
                                        0.50f to androidx.compose.ui.graphics.Color.Transparent,
                                        0.50f to PlyrColors.TrackBufferingStripe,
                                        0.75f to PlyrColors.TrackBufferingStripe,
                                        0.75f to androidx.compose.ui.graphics.Color.Transparent,
                                        1.00f to androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                    start = Offset(unplayedStart + stripeOffset, top + stripeWidth),
                                    end = Offset(unplayedStart + stripeOffset + stripeWidth, top),
                                    tileMode = TileMode.Repeated,
                                ),
                                topLeft = Offset(unplayedStart, top),
                                size = Size(unplayedWidth, trackHeightPx),
                                cornerRadius = CornerRadius(radius, radius),
                            )
                        }
                    }
                }

                if (fraction > 0f) {
                    drawRoundRect(
                        color = PlyrColors.TrackPlayed,
                        topLeft = Offset(0f, top),
                        size = Size(handleCenterX.coerceIn(0f, size.width), trackHeightPx),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                }
            }

            val handleX = handleCenterX - handleSizePx / 2f
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset { IntOffset(handleX.roundToInt(), 0) }
                    .shadow(4.dp, RoundedCornerShape(50))
                    .size(PlyrDimens.SeekbarHandleSize)
                    .clip(RoundedCornerShape(50))
                    .background(PlyrColors.TextPrimary),
            )

            if (isDragging) {
                val tooltipMeasuredWidth = if (tooltipWidthPx > 0) tooltipWidthPx.toFloat() else with(density) { 54.dp.toPx() }
                val tooltipX = handleCenterX - tooltipMeasuredWidth / 2f
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .offset {
                            IntOffset(
                                tooltipX.roundToInt(),
                                (-32.dp.toPx()).roundToInt(),
                            )
                        },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .onSizeChanged { tooltipWidthPx = it.width }
                            .shadow(12.dp, RoundedCornerShape(PlyrDimens.CornerRadiusTooltip))
                            .clip(RoundedCornerShape(PlyrDimens.CornerRadiusTooltip))
                            .background(PlyrColors.ScrubTooltipBackground)
                            .height(24.dp)
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = formatTime(displayPosition),
                            color = PlyrColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 12.sp,
                            style = TextStyle(
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                            ),
                        )
                    }
                    Canvas(
                        modifier = Modifier
                            .offset(y = 4.dp)
                            .size(8.dp, 4.dp),
                    ) {
                        val path = Path().apply {
                            moveTo(0f, 0f)
                            lineTo(size.width, 0f)
                            lineTo(size.width / 2f, size.height)
                            close()
                        }
                        drawPath(path = path, color = PlyrColors.SettingsArrow)
                    }
                }
            }
        }
    }
}
