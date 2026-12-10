package com.vplyr.ui

import android.app.Activity
import android.app.PictureInPictureParams
import android.os.Build
import android.util.Rational
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.vplyr.R
import com.vplyr.extractor.ExtractorUa
import com.vplyr.extractor.JsExecutor
import com.vplyr.player.PlayerViewModel

import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens

@Composable
fun PlyrPlayerScreen(viewModel: PlayerViewModel) {
    val state by viewModel.uiState.collectAsState()
    val surfaceEpoch by viewModel.surfaceEpoch.collectAsState()
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val view = LocalView.current
    val widthDp = configuration.screenWidthDp
    val showOptionalButtons = widthDp >= PlyrDimens.BreakpointNarrow
    val showVolumeSlider = widthDp >= PlyrDimens.BreakpointVeryNarrow
    val narrowTimeDisplay = widthDp < PlyrDimens.BreakpointVeryNarrow

    // Hidden JS engine for extractor decoder scripts (never visible).
    val jsRunner = remember { HiddenJsRunner() }
    LaunchedEffect(jsRunner) {
        viewModel.jsExecutor = object : JsExecutor {
            override suspend fun executeDecoder(script: String, pageUrl: String): String? =
                jsRunner.executeDecoder(script, pageUrl)

            override suspend fun loadPage(url: String): String? =
                jsRunner.loadPage(url)

            override suspend fun loadWatchPage(url: String): String? =
                jsRunner.loadWatchPage(url)

            override suspend fun fetchJsonViaBrowser(
                pageUrl: String,
                apiPath: String,
                headers: Map<String, String>,
            ): String? = jsRunner.fetchJsonViaBrowser(pageUrl, apiPath, headers)
        }
    }

    // Title shares the exact show/hide effect of the controls bar:
    // 400ms fade + vertical slide, driven by the same controlsVisible flag.
    val titleTranslateY by animateFloatAsState(
        targetValue = if (state.controlsVisible) 0f else 1f,
        animationSpec = tween(400),
        label = "titleSlide",
    )
    val titleAlpha by animateFloatAsState(
        targetValue = if (state.controlsVisible) 1f else 0f,
        animationSpec = tween(400),
        label = "titleAlpha",
    )

    // Server's bar shares the same signal/duration, but its motion is mirrored:
    // it enters by sliding DOWN from above and leaves by sliding back UP.
    val serverTranslateY by animateFloatAsState(
        targetValue = if (state.controlsVisible) 0f else -1f,
        animationSpec = tween(400),
        label = "serverSlide",
    )

    val activity = context as? Activity
    if (activity != null) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
    // w.html: rightOffset = (playerRight - settingsButtonRight) + (settingsButtonWidth/2) - 17
    // In our layout from right edge: PadEnd + Scale(32) + gap + PIP?(32+gap) + settingsButtonCenter - 17
    // Arrow is at right:12dp from popup, arrow width 10dp, so arrow center = popup_right - 17dp
    // We need arrow center to align with settings button center.
    // Settings button center from right = PadEnd + Scale(32) + gap + PIP?(32+gap) + 16dp (half button)
    val settingsButtonCenterFromRight = if (showOptionalButtons) {
        PlyrDimens.ControlsBarPaddingEnd + PlyrDimens.ButtonSize + PlyrDimens.ControlsItemSpacing +
            PlyrDimens.ButtonSize + PlyrDimens.ControlsItemSpacing + (PlyrDimens.ButtonSize / 2)
    } else {
        PlyrDimens.ControlsBarPaddingEnd + PlyrDimens.ButtonSize + PlyrDimens.ControlsItemSpacing + (PlyrDimens.ButtonSize / 2)
    }
    // Arrow center from popup right edge = 12dp (arrow padding-end) + 5dp (half arrow width) = 17dp
    val settingsMenuEndPadding = (settingsButtonCenterFromRight - 17.dp).coerceAtLeast(8.dp)
    // w.html: bottom: 58px from player bottom
    val settingsMenuBottomPadding = 58.dp

    DisposableEffect(view, state.hasValidPlaylist, state.playbackEnded) {
        view.keepScreenOn = state.hasValidPlaylist && !state.playbackEnded
        onDispose {
            view.keepScreenOn = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PlyrColors.Background)
            .pointerInput(Unit) {
                detectTapGestures(onTap = { viewModel.onUserInteraction() })
            },
    ) {

        HiddenJsWebView(runner = jsRunner)

        // Extraction states first: the error branches below must not shadow them.
        if (state.extractionLoading) {
            ExtractionOverlay(message = state.extractionMessage)
        }

        val challengeUrl = state.challengeUrl
        if (challengeUrl != null) {
            ChallengeWebView(
                url = challengeUrl,
                userAgent = CHALLENGE_UA,
                onCleared = viewModel::onChallengeSolved,
                onTimeout = viewModel::onChallengeTimeout,
            )
        }

        if (state.extractionLoading || state.challengeUrl != null) {
            return@Box
        }

        if (state.errorMessage != null) {
            ErrorOverlay(
                message = state.errorMessage ?: stringResource(R.string.error_invalid_link),
            )
            // Keep the Server's bar reachable after a failure so the user can
            // switch to another server without leaving the error screen.
            ServerBarLayer(
                state = state,
                viewModel = viewModel,
                alpha = titleAlpha,
                translateY = serverTranslateY,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .padding(
                        start = PlyrDimens.ServerBarPaddingStart,
                        top = PlyrDimens.ServerBarTopOffset,
                        end = PlyrDimens.ServerBarPaddingEnd,
                    ),
            )
            return@Box
        }

        if (!state.hasValidPlaylist) {
            Text(
                text = stringResource(R.string.error_invalid_link),
                color = PlyrColors.TextPrimary,
                modifier = Modifier.align(Alignment.Center),
            )
            return@Box
        }

        VideoSurface(
            player = viewModel.player,
            scaleMode = state.scaleMode,
            videoWidth = state.videoWidth,
            videoHeight = state.videoHeight,
            surfaceEpoch = surfaceEpoch,
            modifier = Modifier.fillMaxSize(),
        )

        if (state.isBuffering) {
            LoadingSpinner(modifier = Modifier.align(Alignment.Center))
        }

        if (state.settingsOpen || state.playlistOpen || state.serversOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(state.settingsOpen, state.playlistOpen, state.serversOpen) {
                        detectTapGestures(onTap = { viewModel.closeMenus() })
                    },
            )
        }

        // Server's bar: top-left, 10dp from the top edge / 20dp from the left,
        // matching the title chip metrics. Hidden when the episode has no
        // servers (list is empty).
        ServerBarLayer(
            state = state,
            viewModel = viewModel,
            alpha = titleAlpha,
            translateY = serverTranslateY,
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(
                    start = PlyrDimens.ServerBarPaddingStart,
                    top = PlyrDimens.ServerBarTopOffset,
                    end = PlyrDimens.ServerBarPaddingEnd,
                ),
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(
                    start = PlyrDimens.TitlePaddingStart,
                    bottom = PlyrDimens.TitleBottomOffset,
                )
                .graphicsLayer {
                    alpha = titleAlpha
                    translationY = titleTranslateY * size.height
                },
        ) {
            val title = state.playlist.getOrNull(state.currentIndex)?.title.orEmpty()
            if (title.isNotEmpty()) {
                TitleChip(
                    title = title,
                    onClick = viewModel::togglePlaylist,
                )
            }
        }

        PlaylistPanel(
            items = state.playlist,
            activeIndex = state.currentIndex,
            visible = state.playlistOpen,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(
                    start = PlyrDimens.PlaylistPaddingH,
                    end = PlyrDimens.PlaylistPaddingH,
                    bottom = PlyrDimens.PlaylistBottomOffset,
                ),
            onItemClick = viewModel::selectPlaylistItem,
        )

        SettingsMenu(
            visible = state.settingsOpen,
            panel = state.settingsPanel,
            qualityOptions = state.qualityOptions,
            selectedQuality = state.selectedQualityLabel,
            selectedSpeedLabel = speedLabel(state.playbackSpeed),
            captionOptions = state.captionOptions,
            selectedCaption = state.selectedCaptionLabel,
            audioOptions = state.audioOptions,
            selectedAudio = state.selectedAudioLabel,
            onPanelChange = viewModel::setSettingsPanel,
            onQualitySelect = viewModel::selectQuality,
            onSpeedSelect = viewModel::selectSpeed,
            onCaptionsSelect = viewModel::selectCaption,
            onAudioSelect = viewModel::selectAudio,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(
                    end = settingsMenuEndPadding,
                    bottom = settingsMenuBottomPadding,
                ),
        )

        ControlsBar(
            state = state,
            viewModel = viewModel,
            showOptionalButtons = showOptionalButtons,
            showVolumeSlider = showVolumeSlider,
            narrowTimeDisplay = narrowTimeDisplay,
            onPipClick = {
                val mainActivity = activity as? com.vplyr.MainActivity
                if (mainActivity != null) {
                    mainActivity.enterPip()
                } else {
                    activity?.enterPipIfSupported()
                }
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/**
 * The Server's bar overlay layer: draws the top-left server selector with the
 * shared controls animation. Rendered both on the normal screen and above the
 * error overlay (so a failed server can be swapped without leaving the error).
 */
@Composable
private fun ServerBarLayer(
    state: com.vplyr.player.PlayerUiState,
    viewModel: PlayerViewModel,
    alpha: Float,
    translateY: Float,
    modifier: Modifier = Modifier,
) {
    if (state.servers.isEmpty()) return
    val context = LocalContext.current
    Box(
        modifier = modifier.graphicsLayer {
            this.alpha = alpha
            translationY = translateY * size.height
        },
    ) {
        ServerBar(
            servers = state.servers,
            selectedServerId = state.selectedServerId,
            defaultServerLabel = state.defaultServerLabel,
            open = state.serversOpen,
            enabled = state.controlsVisible,
            onToggle = viewModel::toggleServers,
            onSelect = viewModel::selectServer,
            onSetDefault = { server ->
                viewModel.setDefaultServer(server)
                Toast.makeText(
                    context,
                    "السيرفر الافتراضي: ${server.label}",
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )
    }
}

private fun speedLabel(speed: Float): String = when (speed) {    0.5f -> "0.5×"
    0.75f -> "0.75×"
    1f -> "Normal"
    1.25f -> "1.25×"
    1.5f -> "1.5×"
    1.75f -> "1.75×"
    2f -> "2×"
    else -> "${speed}×"
}

private const val CHALLENGE_UA = ExtractorUa.ANDROID

fun Activity.enterPipIfSupported() {    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        try {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build(),
            )
        } catch (_: Throwable) { /* Unsupported device */ }
    }
}
