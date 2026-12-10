package com.vplyr.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vplyr.R
import com.vplyr.player.PlayerUiState
import com.vplyr.player.PlayerViewModel
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens

@Composable
fun ControlsBar(
    state: PlayerUiState,
    viewModel: PlayerViewModel,
    showOptionalButtons: Boolean,
    showVolumeSlider: Boolean,
    narrowTimeDisplay: Boolean,
    onPipClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val translateY by animateFloatAsState(
        targetValue = if (state.controlsVisible) 0f else 1f,
        animationSpec = tween(400),
        label = "controlsSlide",
    )
    val alpha by animateFloatAsState(
        targetValue = if (state.controlsVisible) 1f else 0f,
        animationSpec = tween(400),
        label = "controlsAlpha",
    )
    var activeControlId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.controlsVisible) {
        if (!state.controlsVisible) {
            activeControlId = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                this.alpha = alpha
                translationY = translateY * size.height
            }
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        androidx.compose.ui.graphics.Color.Transparent,
                        PlyrColors.ControlsGradientBottom,
                    ),
                ),
            )
            .heightIn(min = PlyrDimens.ControlsBarMinHeight)
            .padding(
                start = PlyrDimens.ControlsBarPaddingStart,
                end = PlyrDimens.ControlsBarPaddingEnd,
                bottom = PlyrDimens.ControlsBarPaddingBottom,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PlyrDimens.ControlsItemSpacing),
        ) {
            if (showOptionalButtons) {
                PlyrIconButton(
                    icon = painterResource(R.drawable.ic_rewind_10),
                    contentDescription = stringResource(R.string.cd_rewind),
                    onClick = viewModel::seekBack10,
                    selected = activeControlId == "rewind",
                    onActivate = { activeControlId = "rewind" },
                )
            }

            PlyrIconButton(
                icon = painterResource(
                    if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                ),
                contentDescription = stringResource(
                    if (state.isPlaying) R.string.cd_pause else R.string.cd_play,
                ),
                onClick = viewModel::togglePlayPause,
                expanded = !state.isPlaying && activeControlId == null,
                selected = activeControlId == "playPause",
                onActivate = { activeControlId = "playPause" },
            )

            if (showOptionalButtons) {
                PlyrIconButton(
                    icon = painterResource(R.drawable.ic_fast_forward_10),
                    contentDescription = stringResource(R.string.cd_forward),
                    onClick = viewModel::seekForward10,
                    selected = activeControlId == "forward",
                    onActivate = { activeControlId = "forward" },
                )
            }

            // Time cluster: seek line + remaining time behave as one unit
            // (wireframe .plyr__progress__container + .plyr__time).
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PlyrDimens.ControlsItemSpacing),
            ) {
                PlyrSeekBar(
                    positionMs = state.positionMs,
                    bufferedMs = state.bufferedPositionMs,
                    durationMs = state.durationMs,
                    isBuffering = state.isBuffering,
                    onSeek = viewModel::seekTo,
                    onInteraction = viewModel::onUserInteraction,
                    modifier = Modifier.weight(1f),
                )

                TimeDisplay(
                    remainingMs = (state.durationMs - state.positionMs).coerceAtLeast(0),
                    narrow = narrowTimeDisplay,
                )
            }

            // Volume cluster: icon + slider as one unit with balanced 5dp
            // margins on both sides of the slider (wireframe .plyr__volume),
            // so the slider no longer looks closer to Settings than to Volume.
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VolumeControl(
                    volume = state.volume,
                    isMuted = state.isMuted,
                    showSlider = showVolumeSlider,
                    onVolumeChange = viewModel::setVolume,
                    onToggleMute = viewModel::toggleMute,
                    selected = activeControlId == "volume",
                    onActivate = { activeControlId = "volume" },
                )
                if (showVolumeSlider) {
                    Spacer(modifier = Modifier.width(5.dp))
                }
            }

            val settingsRotation by animateFloatAsState(
                targetValue = if (state.settingsOpen) 90f else 0f,
                animationSpec = tween(300),
                label = "settingsRotation",
            )

            PlyrIconButton(
                icon = painterResource(R.drawable.ic_settings),
                contentDescription = stringResource(R.string.cd_settings),
                onClick = viewModel::toggleSettings,
                expanded = state.settingsOpen,
                rotationDegrees = settingsRotation,
                selected = activeControlId == "settings",
                onActivate = { activeControlId = "settings" },
            )

            if (showOptionalButtons) {
                PlyrIconButton(
                    icon = painterResource(R.drawable.ic_pip),
                    contentDescription = stringResource(R.string.cd_pip),
                    onClick = onPipClick,
                    selected = activeControlId == "pip",
                    onActivate = { activeControlId = "pip" },
                )
            }

            PlyrIconButton(
                icon = painterResource(R.drawable.ic_scale_mode),
                contentDescription = stringResource(R.string.cd_scale_mode),
                onClick = viewModel::cycleScaleMode,
                selected = activeControlId == "scale",
                onActivate = { activeControlId = "scale" },
            )
        }
    }
}

@Composable
private fun TimeDisplay(remainingMs: Long, narrow: Boolean) {
    Text(
        text = "-${formatTime(remainingMs)}",
        color = PlyrColors.TextPrimary90,
        fontSize = if (narrow) PlyrDimens.TimeDisplayFontSizeNarrow else PlyrDimens.TimeDisplayFontSize,
        modifier = Modifier.padding(horizontal = PlyrDimens.TimeDisplayPaddingH),
    )
}
