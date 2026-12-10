package com.vplyr.ui

import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import androidx.media3.ui.compose.modifiers.resizeWithContentScale
import androidx.media3.ui.compose.state.rememberPresentationState
import com.vplyr.player.VideoScaleMode

@OptIn(UnstableApi::class)
@Composable
fun VideoSurface(
    player: Player,
    scaleMode: VideoScaleMode,
    videoWidth: Int,
    videoHeight: Int,
    surfaceEpoch: Int = 0,
    modifier: Modifier = Modifier,
) {
    val presentationState = rememberPresentationState(player)

    key(surfaceEpoch) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            when (scaleMode) {
                VideoScaleMode.Fill -> {
                    PlayerSurface(
                        player = player,
                        surfaceType = SURFACE_TYPE_SURFACE_VIEW,
                        modifier = Modifier
                            .fillMaxSize()
                            .resizeWithContentScale(
                                ContentScale.FillBounds,
                                presentationState.videoSizeDp,
                            ),
                    )
                }

                VideoScaleMode.Fit -> {
                    PlayerSurface(
                        player = player,
                        surfaceType = SURFACE_TYPE_SURFACE_VIEW,
                        modifier = Modifier
                            .fillMaxSize()
                            .resizeWithContentScale(
                                ContentScale.Fit,
                                presentationState.videoSizeDp,
                            ),
                    )
                }

                VideoScaleMode.Zoom -> {
                    PlayerSurface(
                        player = player,
                        surfaceType = SURFACE_TYPE_SURFACE_VIEW,
                        modifier = Modifier
                            .fillMaxSize()
                            .resizeWithContentScale(
                                ContentScale.Crop,
                                presentationState.videoSizeDp,
                            ),
                    )
                }
            }
        }
    }
}
