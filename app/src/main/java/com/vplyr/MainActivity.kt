package com.vplyr

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.core.view.WindowInsetsCompat
import com.vplyr.main.MainScreen
import com.vplyr.main.MainViewModel
import com.vplyr.main.Screen
import com.vplyr.pip.CustomPipManager
import com.vplyr.pip.PipEnvironment
import com.vplyr.player.DeepLinkParser
import kotlinx.coroutines.launch
import com.vplyr.player.DeepLinkResult
import com.vplyr.player.PlayerViewModel
import com.vplyr.extractor.JsExecutor
import com.vplyr.theme.PlyrColors
import com.vplyr.ui.HiddenJsRunner
import com.vplyr.ui.HiddenJsWebView
import com.vplyr.ui.PlyrPlayerScreen

class MainActivity : ComponentActivity() {
    val viewModel: PlayerViewModel by viewModels()
    private val mainViewModel: MainViewModel by viewModels()

    /**
     * The hidden browser lives at activity level, composed regardless of
     * the visible screen. It used to live inside PlyrPlayerScreen, so any
     * extraction started from the main screen (or after leaving the
     * player) found no attached WebView and failed with
     * "Browser unavailable".
     */
    private val jsRunner = HiddenJsRunner()

    companion object {
        const val ACTION_EXPAND_PIP = "com.vplyr.ACTION_EXPAND_PIP"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { deleteSharedPreferences("vplyr_telegram_bot_prefs") } catch (_: Throwable) {}
        enableEdgeToEdge()

        mainViewModel.attachPlayer(viewModel)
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

        setContent {
            val screen by mainViewModel.screen.collectAsState()
            val ui by mainViewModel.ui.collectAsState()
            val context = LocalContext.current
            val activity = context as? Activity

            // Portrait for the new main screen, landscape for the player. The
            // player itself is untouched: it still gets the full-screen
            // sensor-landscape canvas it was built for.
            LaunchedEffect(screen, ui.day) {
                if (activity != null) {
                    activity.requestedOrientation = if (screen == Screen.MAIN) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                }
                if (screen == Screen.MAIN) {
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.show(WindowInsetsCompat.Type.systemBars())
                    controller.isAppearanceLightStatusBars = ui.day
                    controller.isAppearanceLightNavigationBars = ui.day
                }
            }

            Surface(
                modifier = Modifier.fillMaxSize(),
                color = PlyrColors.Background,
            ) {
                // Always composed (1px): extraction from any screen finds
                // a ready hidden browser.
                HiddenJsWebView(runner = jsRunner)
                if (screen == Screen.PLAYER) {
                    PlyrPlayerScreen(viewModel = viewModel)
                } else {
                    MainScreen(vm = mainViewModel)
                }
            }

            BackHandler(enabled = screen == Screen.PLAYER) {
                mainViewModel.showMain()
            }
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        // Returning from PiP expand — onResume handles re-bind.
        if (intent.action == ACTION_EXPAND_PIP) {
            return
        }

        // Normal re-entry with no data — nothing to do
        if (intent.data == null && intent.action != Intent.ACTION_SEND) {
            return
        }

        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // If Custom PiP is showing, tear it down first (detach TextureView),
        // then force Compose SurfaceView to re-bind.
        val pip = CustomPipManager.getInstance(this)
        if (pip.isShowingPip) {
            pip.dismissPip(finishPlayback = false)
        }
        viewModel.bumpSurfaceEpoch()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Use the actual player state (not the UI state which may lag behind)
        val actuallyPlaying = try {
            viewModel.player.isPlaying || viewModel.player.playWhenReady
        } catch (_: Exception) { false }
        android.util.Log.d("CustomPip", "onUserLeaveHint: isPlaying=$actuallyPlaying, uiPlaying=${viewModel.uiState.value.isPlaying}")
        if (actuallyPlaying) {
            enterPip()
        }
    }

    override fun onStop() {
        super.onStop()
        // Never leak audio behind the extraction screen or after exit:
        // pause unless we are visibly in picture-in-picture mode or Custom PiP is active.
        val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        val inCustomPip = CustomPipManager.getInstance(this).isShowingPip
        if (!inSystemPip && !inCustomPip) {
            viewModel.pausePlayback()
        }
    }

    fun enterPip() {
        android.util.Log.d("CustomPip", "enterPip called, canDrawOverlays=${PipEnvironment.canDrawOverlays(this)}")
        // 1. Try Custom Telegram-style PiP first if overlay permission is granted
        if (PipEnvironment.canDrawOverlays(this)) {
            CustomPipManager.getInstance(this).showPip(this, viewModel.player)
            // Move activity to back so overlay floats above other apps / launcher
            moveTaskToBack(true)
            return
        }

        // 2. If overlay permission is not granted, request permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                return
            } catch (_: Throwable) {}
        }

        // 3. Fallback to system PiP
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val state = viewModel.uiState.value
            val aspect = if (state.videoWidth > 0 && state.videoHeight > 0) {
                Rational(state.videoWidth, state.videoHeight)
            } else {
                Rational(16, 9)
            }
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(aspect)
                        .build(),
                )
            } catch (_: Throwable) {
                // Fallback for unsupported devices
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        // The exact string the app receives, so a link that misroutes can be
        // read off a logcat or an error screen instead of guessed at.
        runCatching {
            android.util.Log.i("VplyrIntent", "action=" + intent?.action + " data=" + intent?.data)
        }
        // Shared text from YouTube app (or anywhere): pull the first YouTube URL.
        if (intent?.action == Intent.ACTION_SEND) {
            val text = (intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty() + " " +
                intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty())
            val url = com.vplyr.player.extractYoutubeUrl(text)
            if (url != null) {
                viewModel.loadPlaylist(
                    listOf(com.vplyr.player.PlaylistItem(title = "YouTube video", src = url)),
                )
                mainViewModel.enterPlayer()
            } else {
                mainViewModel.showMain()
                viewModel.setError(getString(R.string.error_invalid_link))
            }
            return
        }

        val uri: Uri = intent?.data ?: run {
            // Plain launch (icon tap): the main screen, not an error overlay.
            mainViewModel.showMain()
            return
        }

        // mode=download (or dl=1) sits next to the data blob: same items, but
        // queued as a download instead of opened in the player. No flag at all
        // keeps the original behaviour, so watch links are untouched.
        val wantsDownload = uri.getQueryParameter("mode")?.equals("download", ignoreCase = true) == true ||
            uri.getQueryParameter("dl") == "1"

        if (uri.scheme == "vplyr" && uri.host == "open") {
            // Bot Ostora watch links: vplyr://open?ostora=<id> carries no
            // data blob; the app fetches episodes from the Ostora API using
            // the Settings configuration and opens the player episode list.
            val ostoraId = DeepLinkParser.parseOstoraId(uri.getQueryParameter("ostora"))
            if (ostoraId != null) {
                val item = com.vplyr.player.PlaylistItem(
                    title = "الأسطورة",
                    src = "",
                    extractor = "ostora",
                    pageUrl = ostoraId,
                )
                if (wantsDownload) {
                    // Bot download links (?dl=1 -> mode=download) must open the
                    // episode list to pick an episode, never the player.
                    mainViewModel.downloadDeepLinkItem(item)
                } else {
                    viewModel.loadPlaylist(listOf(item))
                    mainViewModel.enterPlayer()
                }
                return
            }
            when (val result = DeepLinkParser.parse(uri.getQueryParameter("data"))) {
                is DeepLinkResult.Success -> {
                    if (wantsDownload) {
                        val first = result.items.firstOrNull()
                        if (first != null && !first.extractor.isNullOrBlank() && !first.pageUrl.isNullOrBlank()) {
                            // A series page: the sheet starts at the episode list.
                            mainViewModel.downloadDeepLinkItem(first)
                        } else {
                            lifecycleScope.launch {
                                val spec = runCatching { viewModel.resolveDeepLinkDownload(result.items) }.getOrNull()
                                if (spec != null) {
                                    mainViewModel.downloadDeepLink(spec)
                                } else {
                                    mainViewModel.showMain()
                                    viewModel.setError(getString(R.string.error_invalid_link))
                                }
                            }
                        }
                    } else {
                        viewModel.loadPlaylist(result.items)
                        mainViewModel.enterPlayer()
                    }
                }
                is DeepLinkResult.Error -> {
                    mainViewModel.showMain()
                    viewModel.setError("Link rejected: " + result.message + " (received: " + uri.toString().take(200) + ")")
                }
            }
            return
        }

        // The bot's https bridge (/w/<id>?dl=1) may land here instead of
        // redirecting: read its vplyr:// target and route exactly like it,
        // so download links open the episode list, not the player.
        if ((uri.scheme == "http" || uri.scheme == "https") &&
            Regex("/w/\\d+").matches(uri.path.orEmpty())
        ) {
            val bridge = uri.toString()
            lifecycleScope.launch {
                val html = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        java.net.URL(bridge).openConnection().apply {
                            connectTimeout = 15000; readTimeout = 15000
                        }.getInputStream().bufferedReader().readText()
                    }.getOrNull()
                }
                val ostoraId = html?.let {
                    Regex("ostora=(\\d+)").find(it)?.groupValues?.get(1)
                }
                val title = html?.let {
                    Regex("<title>([^<]+)</title>").find(it)?.groupValues?.get(1)?.trim()
                }
                if (ostoraId != null) {
                    val item = com.vplyr.player.PlaylistItem(
                        title = title?.ifBlank { null } ?: "الأسطورة",
                        src = "",
                        extractor = "ostora",
                        pageUrl = ostoraId,
                    )
                    if (wantsDownload || html.contains("mode=download")) {
                        mainViewModel.downloadDeepLinkItem(item)
                    } else {
                        viewModel.loadPlaylist(listOf(item))
                        mainViewModel.enterPlayer()
                    }
                } else {
                    mainViewModel.showMain()
                    viewModel.setError(getString(R.string.error_invalid_link))
                }
            }
            return
        }

        if ((uri.scheme == "http" || uri.scheme == "https") && wantsDownload) {
            mainViewModel.downloadDirectUrl(uri.toString())
            return
        }

        // Direct YouTube links opened in vplyr (browser "open with" / taps).
        if ((uri.scheme == "http" || uri.scheme == "https") &&
            com.vplyr.player.isYoutubeHost(uri.host)
        ) {
            viewModel.loadPlaylist(
                listOf(com.vplyr.player.PlaylistItem(title = "YouTube video", src = uri.toString())),
            )
            mainViewModel.enterPlayer()
            return
        }

        viewModel.setError(getString(R.string.error_invalid_link))
    }
}
