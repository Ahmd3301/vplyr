package com.vplyr.main

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Title
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import com.vplyr.download.dash.DashDownloadState
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import com.vplyr.download.DownloadStatus
import com.vplyr.download.DownloadTask
import com.vplyr.history.HistoryEntry
import java.util.Locale
import android.Manifest
import androidx.annotation.RequiresApi
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect as AndroidRenderEffect
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key

/**
 * The main screen: the reference design rebuilt in Compose against the app's
 * own player. Two screens total - this one and the untouched player.
 */
@Composable
fun MainScreen(vm: MainViewModel) {
    val state by vm.ui.collectAsState()
    val tokens = if (state.day) DayTokens else NightTokens
    CompositionLocalProvider(LocalTokens provides tokens) {
        MainContent(vm, state)
    }
}

/**
 * saturate(140%) from the reference .hdr::before, which Haze 1.4 cannot
 * express (tints only, no color-filter API). Applied as a RenderEffect
 * color filter on the scrim layer itself, so it saturates the blurred
 * backdrop Haze draws into that layer. Lazily created and only read on
 * API 32+ (where Haze enables blur by default), so older devices keep
 * the plain fallback tint untouched.
 */
@get:RequiresApi(Build.VERSION_CODES.S_V2)
private val ScrimSaturationEffect by lazy {
    AndroidRenderEffect.createColorFilterEffect(
        ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.4f) }),
    ).asComposeRenderEffect()
}

/** .surf from the reference: translucent surface, 1px border, soft shadow. */
private fun Modifier.surf(t: Tokens, radius: Dp, hazeState: HazeState? = null): Modifier {
    val shape = RoundedCornerShape(radius)
    var m = this.shadow(8.dp, shape, ambientColor = t.sh, spotColor = t.sh).clip(shape)
    m = if (hazeState != null) {
        // .hdr .surf { backdrop-filter: blur(18px) } over --surf tint.
        // Haze 1.4 has no saturation control; tint/noise match the reference
        // (noise 0). Below Android 12 Haze draws the fallback tint scrim.
        m.hazeEffect(
            state = hazeState,
            style = HazeStyle(
                backgroundColor = t.bg,
                tints = listOf(HazeTint(t.surf)),
                blurRadius = 18.dp,
                noiseFactor = 0f,
                fallbackTint = HazeTint(t.surf),
            ),
        )
    } else {
        m.background(t.surf)
    }
    return m.border(1.dp, t.bd, shape)
}

@Composable
private fun MainContent(vm: MainViewModel, s: MainUiState) {
    val t = LocalTokens.current
    var headerHeight by remember { mutableStateOf(0.dp) }
    var actsTop by remember { mutableStateOf(0.dp) }
    var menuMounted by remember { mutableStateOf(false) }
    val hazeState = remember { HazeState() }
    LaunchedEffect(s.menuOpen) { if (s.menuOpen) menuMounted = true }
    val pagerState = rememberPagerState(initialPage = s.tab) { 3 }

    LaunchedEffect(s.tab) {
        if (!pagerState.isScrollInProgress && pagerState.currentPage != s.tab) {
            pagerState.animateScrollToPage(s.tab, animationSpec = tween(360, easing = EaseSpring))
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { page ->
            if (page != vm.ui.value.tab) vm.setTab(page)
        }
    }

    Box(Modifier.fillMaxSize().background(t.bg), contentAlignment = Alignment.TopCenter) {
      Box(Modifier.widthIn(max = Dimens.shellMaxWidth).fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(top = headerHeight).hazeSource(hazeState)) {
            if (s.settingsOpen) {
                SettingsPage(vm, s)
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    when (page) {
                        0 -> StreamPage(vm, s)
                        1 -> HistoryPage(vm, s)
                        else -> DownloadPage(vm, s)
                    }
                }
            }
            val pendingDownload by vm.pending.collectAsState()
            pendingDownload?.let { DownloadOptionsSheet(vm, it) }
        }

        Header(
            vm = vm,
            s = s,
            pagerState = pagerState,
            hazeState = hazeState,
            onHeight = { headerHeight = it },
            onActsTop = { actsTop = it },
        )

        s.message?.let { message ->
            MessagePill(message) { vm.clearMessage() }
        }

        if (menuMounted) {
            MenuOverlay(vm, s, actsTop = actsTop, hazeState = hazeState, onExitFinished = { menuMounted = false })
        }
        if (s.confirmClearOpen) {
            ConfirmDialog(
                onCancel = { vm.dismissClearHistory() },
                onConfirm = { vm.confirmClearHistory() },
            )
        }
      }
    }
}

@Composable
private fun Header(
    vm: MainViewModel,
    s: MainUiState,
    pagerState: PagerState,
    hazeState: HazeState,
    onHeight: (Dp) -> Unit,
    onActsTop: (Dp) -> Unit,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    var columnHeight by remember { mutableStateOf(0.dp) }
    Box(Modifier.fillMaxWidth()) {
        // .hdr::before scrim, exact reference values:
        // backdrop-filter: saturate(140%) blur(10px);
        // background: linear-gradient(rgba(--sc,.95) 0%, .85 52%, .45 78%, 0 100%);
        // mask-image: linear-gradient(#000 66%, transparent 100%).
        // Blur, gradient tint and mask match exactly, noise 0; the
        // saturate(140%) is the graphicsLayer RenderEffect below (Haze 1.4
        // has no color-filter API). Fallback tint keeps the scrim readable
        // below Android 12.
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.gap)
                .height(columnHeight + Dimens.gap)
                .graphicsLayer {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
                        renderEffect = ScrimSaturationEffect
                    }
                }
                .hazeEffect(state = hazeState) {
                    blurRadius = 10.dp
                    noiseFactor = 0f
                    backgroundColor = t.bg
                    tints = listOf(
                        HazeTint(
                            Brush.verticalGradient(
                                0f to t.scrim.copy(alpha = 0.95f),
                                0.52f to t.scrim.copy(alpha = 0.85f),
                                0.78f to t.scrim.copy(alpha = 0.45f),
                                1f to Color.Transparent,
                            ),
                        ),
                    )
                    fallbackTint = HazeTint(
                        Brush.verticalGradient(
                            0f to t.scrim.copy(alpha = 0.95f),
                            0.52f to t.scrim.copy(alpha = 0.85f),
                            0.78f to t.scrim.copy(alpha = 0.45f),
                            1f to Color.Transparent,
                        ),
                    )
                    mask = Brush.verticalGradient(
                        0f to Color.Black,
                        0.66f to Color.Black,
                        1f to Color.Transparent,
                    )
                },
        )
        Column(
            Modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    columnHeight = with(density) { coords.size.height.toDp() }
                    onHeight(columnHeight)
                }
                .statusBarsPadding()
                .padding(horizontal = Dimens.gap)
                .padding(top = Dimens.headerTop),
        ) {
            Stage(vm, s, onActsTop, hazeState)
            if (!s.settingsOpen) {
                Spacer(Modifier.height(Dimens.gap))
                TabBar(vm, s, pagerState, hazeState)
            }
        }
    }
}

@Composable
private fun Stage(vm: MainViewModel, s: MainUiState, onActsTop: (Dp) -> Unit, hazeState: HazeState) {
    // .top: opacity .22s, transform .26s var(--e); scale(.94) when search opens.
    val topAnim by animateFloatAsState(
        targetValue = if (s.searchOpen) 1f else 0f,
        animationSpec = tween(260, easing = EaseOutStrong),
        label = "topMorph",
    )
    // .sbar: enter opacity .24s / transform .32s var(--e);
    // exit opacity .2s / transform .26s var(--o).
    val sbarAnim by animateFloatAsState(
        targetValue = if (s.searchOpen) 1f else 0f,
        animationSpec = if (s.searchOpen) tween(320, easing = EaseOutStrong)
            else tween(260, easing = EaseStandard),
        label = "searchMorph",
    )
    Box(Modifier.fillMaxWidth().height(Dimens.pillHeight)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(Dimens.pillHeight)
                .graphicsLayer {
                    alpha = 1f - topAnim
                    val k = 1f - 0.06f * topAnim
                    scaleX = k
                    scaleY = k
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.gap),
        ) {
            BrandPill(vm, s, hazeState)
            if (!s.settingsOpen) {
                Spacer(Modifier.weight(1f))
                ActionsPill(vm, s, onActsTop, hazeState)
            }
        }
        if (sbarAnim > 0.01f || s.searchOpen) {
            SearchBar(vm, s, sbarAnim, hazeState)
        }
    }
}

@Composable
private fun BrandPill(vm: MainViewModel, s: MainUiState, hazeState: HazeState) {
    val t = LocalTokens.current
    val back = s.settingsOpen
    Row(
        Modifier
            .height(Dimens.pillHeight)
            .animateContentSize(animationSpec = tween(300, easing = EaseSpring))
            .surf(t, Dimens.pillRadius, hazeState)
            .padding(3.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = back || !s.searchOpen,
            ) {
                if (back) vm.closeSettings()
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .height(34.dp)
                .widthIn(min = 34.dp)
                .clip(if (back) CircleShape else RoundedCornerShape(16.dp))
                .background(t.pill)
                .padding(start = if (back) 0.dp else 12.dp, end = if (back) 0.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = if (back) Icons.Rounded.ArrowBack else Icons.Rounded.PlayCircle,
                contentDescription = if (back) "Back" else "vplyr",
                tint = t.p1,
                modifier = Modifier.size(18.dp),
            )
            if (!back) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "vplyr",
                    color = t.p1,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ActionsPill(vm: MainViewModel, s: MainUiState, onActsTop: (Dp) -> Unit, hazeState: HazeState) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    // .acts.morph while the menu is open: opacity 0, scale(.92),
    // transition opacity .2s / transform .24s var(--e) (from .pill).
    val morph by animateFloatAsState(
        targetValue = if (s.menuOpen) 1f else 0f,
        animationSpec = tween(240, easing = EaseOutStrong),
        label = "actsMorph",
    )
    Row(
        Modifier
            .width(74.dp)
            .height(Dimens.pillHeight)
            .onGloballyPositioned { coords ->
                onActsTop(with(density) { coords.boundsInRoot().top.toDp() })
            }
            .graphicsLayer {
                alpha = 1f - morph
                val k = 1f - 0.08f * morph
                scaleX = k
                scaleY = k
            }
            .surf(t, Dimens.pillRadius, hazeState)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        CircleIconButton(Icons.Rounded.Search, "Search", enabled = !s.searchOpen && !s.menuOpen) { vm.openSearch() }
        CircleIconButton(Icons.Rounded.MoreVert, "More", enabled = !s.searchOpen && !s.menuOpen) { vm.toggleMenu() }
    }
}

@Composable
private fun SearchBar(vm: MainViewModel, s: MainUiState, morph: Float, hazeState: HazeState) {
    val t = LocalTokens.current
    val focus = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    var widthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    LaunchedEffect(s.searchOpen) {
        if (s.searchOpen) {
            delay(80)
            try { focusRequester.requestFocus() } catch (_: Exception) { }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(Dimens.pillHeight)
            .onSizeChanged { widthPx = it.width }
            .graphicsLayer {
                alpha = morph
                scaleX = 0.72f + 0.28f * morph
                scaleY = 0.88f + 0.12f * morph
                // transform-origin: calc(100% - 54px) center
                val originX = if (widthPx > 0) {
                    1f - with(density) { 54.dp.toPx() } / widthPx
                } else 1f
                transformOrigin = TransformOrigin(originX.coerceIn(0f, 1f), 0.5f)
            }
            .surf(t, Dimens.pillRadius, hazeState)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Search, null, tint = t.sub, modifier = Modifier.size(18.dp))
        }
        BasicTextField(
            value = s.searchQuery,
            onValueChange = { vm.setSearchQuery(it) },
            singleLine = true,
            textStyle = TextStyle(color = t.tx, fontSize = 15.sp),
            cursorBrush = SolidColor(t.p1),
            modifier = Modifier.weight(1f).focusRequester(focusRequester),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (s.searchQuery.isEmpty()) {
                        Text("Search streams...", color = t.sub.copy(alpha = 0.7f), fontSize = 15.sp)
                    }
                    inner()
                }
            },
        )
        CircleIconButton(Icons.Rounded.Close, "Close search", enabled = true) {
            focus.clearFocus()
            vm.closeSearch()
        }
    }
}

@Composable
private fun CircleIconButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = if (pressed) t.pill else Color.Transparent,
        animationSpec = tween(180), label = "cbtnBg",
    )
    val fg by animateColorAsState(
        targetValue = if (pressed) t.p1 else t.sub,
        animationSpec = tween(180), label = "cbtnFg",
    )
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = fg, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun TabBar(vm: MainViewModel, s: MainUiState, pagerState: PagerState, hazeState: HazeState) {
    val t = LocalTokens.current
    val labels = listOf("Stream", "History", "Download")

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(Dimens.tabBarHeight)
            .surf(t, Dimens.tabBarRadius, hazeState)
            // Keep the sliding indicator inside the bar even while its
            // graphicsLayer translates during a pager swipe.
            .clip(RoundedCornerShape(Dimens.tabBarRadius)),
    ) {
        // Sliding indicator, positioned deterministically from the bar
        // width (reference: 3px inner padding, 2px gap, radius 14) and
        // clamped inside the bar, instead of measured tab bounds that
        // could go stale and let the pill overflow the TabBar.
        val inset = 3.dp
        val gap = 2.dp
        val tabWidth = (maxWidth - inset * 2 - gap * 2) / 3
        val leftState = remember(pagerState, tabWidth) {
            derivedStateOf {
                val at = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f)
                inset + (tabWidth + gap) * at
            }
        }
        Box(
            Modifier
                .offset { IntOffset(leftState.value.roundToPx(), 0) }
                .width(tabWidth)
                .fillMaxHeight()
                .padding(vertical = 3.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(t.pill),
        )
        Row(
            Modifier.fillMaxSize().padding(horizontal = 3.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            labels.forEachIndexed { index, label ->
                val active = s.tab == index
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            vm.setTab(index)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val labelColor by animateColorAsState(
                        targetValue = if (active) t.p1 else t.tab,
                        animationSpec = tween(180), label = "tabColor",
                    )
                    Text(
                        text = label,
                        color = labelColor,
                        fontSize = 12.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessagePill(message: String, onDone: () -> Unit) {
    val t = LocalTokens.current
    LaunchedEffect(message) {
        delay(2600)
        onDone()
    }
    Box(
        Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = 24.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Row(
            Modifier
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(t.card)
                .border(1.dp, t.bd, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(message, color = t.tx, fontSize = 13.sp)
        }
    }
}

@Composable
private fun StreamPage(vm: MainViewModel, s: MainUiState) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.gap)
            .padding(top = Dimens.gap, bottom = 18.dp),
    ) {
        SetCard {
            SetTitle("Stream")
            FieldRow(
                icon = Icons.Rounded.Title,
                label = "Title (Optional)",
                value = s.title,
                onValueChange = { vm.setField(Field.Title, it) },
                placeholder = "Stream name",
            )
            FieldRow(
                icon = Icons.Rounded.Link,
                label = if (s.resumingFromMs > 0) "Stream URL - resumes at " + clock(s.resumingFromMs) else "Stream URL",
                value = s.url,
                onValueChange = { vm.setField(Field.Url, it) },
                placeholder = "MP4, M3U8, MPD...",
                keyboardType = KeyboardType.Uri,
                trailing = {
                    SmallIconButton(Icons.Rounded.ContentPaste, "Paste") {
                        clipboard.getText()?.text?.let { vm.setField(Field.Url, it) }
                    }
                },
            )
        }

        Spacer(Modifier.height(10.dp))

        SetCard {
            SetTitle("Headers")
            FieldRow(
                icon = Icons.Rounded.Devices,
                label = "User-Agent",
                value = s.userAgent,
                onValueChange = { vm.setField(Field.UserAgent, it) },
                placeholder = "Mozilla/5.0...",
            )
            FieldRow(
                icon = Icons.Rounded.Public,
                label = "Referer",
                value = s.referer,
                onValueChange = { vm.setField(Field.Referer, it) },
                placeholder = "https://site.com/",
                keyboardType = KeyboardType.Uri,
            )
            FieldRow(
                icon = Icons.Rounded.Language,
                label = "Origin",
                value = s.origin,
                onValueChange = { vm.setField(Field.Origin, it) },
                placeholder = "https://site.com",
                keyboardType = KeyboardType.Uri,
            )
            FieldRow(
                icon = Icons.Rounded.Tune,
                label = "Extra Headers",
                value = s.extraHeaders,
                onValueChange = { vm.setField(Field.ExtraHeaders, it) },
                placeholder = "Authorization: Bearer ... ; Cookie: ...",
            )
        }

        Spacer(Modifier.height(10.dp))

        SetCard {
            SetTitle("DRM")
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DrmKind.entries.forEach { kind ->
                    DrmPill(
                        label = kind.label,
                        active = s.drm == kind,
                        modifier = Modifier.weight(1f),
                        onClick = { vm.setDrm(kind) },
                    )
                }
            }
            when (s.drm) {
                DrmKind.CLEARKEY -> {
                    FieldRow(
                        icon = Icons.Rounded.Key,
                        label = "Key",
                        value = s.drmKey,
                        onValueChange = { vm.setField(Field.DrmKey, it) },
                        placeholder = "Hex or Base64 key",
                    )
                    FieldRow(
                        icon = Icons.Rounded.Fingerprint,
                        label = "KID",
                        value = s.drmKid,
                        onValueChange = { vm.setField(Field.DrmKid, it) },
                        placeholder = "Hex or Base64 KID",
                    )
                }
                DrmKind.PLAYREADY, DrmKind.WIDEVINE -> {
                    FieldRow(
                        icon = Icons.Rounded.VerifiedUser,
                        label = "License Server URL",
                        value = s.licenseUrl,
                        onValueChange = { vm.setField(Field.LicenseUrl, it) },
                        placeholder = "https://license.example.com/...",
                        keyboardType = KeyboardType.Uri,
                    )
                }
                DrmKind.NONE -> Unit
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.gap)) {
            GlassButton(
                modifier = Modifier.weight(1f).height(44.dp),
                onClick = { vm.play() },
                background = LocalTokens.current.pill,
                borderColor = LocalTokens.current.p1.copy(alpha = 0.3f),
            ) {
                Icon(Icons.Rounded.PlayArrow, null, tint = LocalTokens.current.p1, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Play", color = LocalTokens.current.p1, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            }
            GlassButton(
                modifier = Modifier.width(124.dp).height(44.dp),
                onClick = {
                    askNotificationPermission(context, permissionLauncher)
                    vm.download()
                },
            ) {
                Icon(Icons.Rounded.Download, null, tint = LocalTokens.current.tx, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Download", color = LocalTokens.current.tx, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun HistoryPage(vm: MainViewModel, s: MainUiState) {
    val entries = vm.history.entries.collectAsState().value
    val query = s.searchQuery.trim()
    val shown = if (query.isEmpty()) {
        entries
    } else {
        entries.filter { it.title.contains(query, true) || it.url.contains(query, true) }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.gap)
            .padding(top = Dimens.gap, bottom = 18.dp),
    ) {
        SetCard {
            SetTitle("Continue Watching")
            if (shown.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp)) {
                    Text("History is empty", color = LocalTokens.current.sub, fontSize = 12.sp)
                }
            } else {
                shown.forEach { entry ->
                    key(entry.id) { HistoryRow(vm, entry) }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(vm: MainViewModel, entry: HistoryEntry) {
    val t = LocalTokens.current
    val drm = DrmKind.of(entry.drmKind)
    val icon = when {
        entry.positionMs > 0 -> Icons.Rounded.History
        drm == DrmKind.CLEARKEY -> Icons.Rounded.LockOpen
        drm != DrmKind.NONE -> Icons.Rounded.VerifiedUser
        else -> Icons.Rounded.Link
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                vm.loadToStream(entry)
            }
            .padding(horizontal = 14.dp, vertical = 9.dp)
            .heightIn(min = Dimens.rowMinHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (entry.positionMs > 0) t.p1 else t.sub, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.title.ifBlank { entry.url },
                color = t.tx,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                historySubtitle(entry),
                color = t.sub,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.durationMs > 0 && entry.positionMs > 0) {
                Spacer(Modifier.height(6.dp))
                ProgressTrack((entry.positionMs.toFloat() / entry.durationMs.toFloat()).coerceIn(0f, 1f))
            }
        }
        Spacer(Modifier.width(8.dp))
        Badge(if (drm == DrmKind.NONE) "Resume" else drm.label)
    }
}

/** ClearKey download progress, inline in the downloads list (no own button). */
@Composable
private fun DashProgressCard() {
    val state = DashDownloadState.state.collectAsState().value
    if (!state.running && state.finishedPath == null && state.error == null) return
    val t = LocalTokens.current
    SetCard {
        SetTitle("ClearKey download")
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
            if (state.running) {
                ProgressTrack(state.progress)
                Spacer(Modifier.height(6.dp))
            }
            Text(
                state.error ?: state.message.ifBlank { state.phase + " " + state.done + "/" + state.total },
                color = if (state.error != null) t.err else t.sub,
                fontSize = 12.sp,
            )
            if (state.swappedKeys) {
                Text("Keys were swapped automatically", color = t.sub, fontSize = 11.sp)
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun DownloadPage(vm: MainViewModel, s: MainUiState) {
    val tasks = vm.engine.tasks.collectAsState().value
    val query = s.searchQuery.trim()
    fun match(task: DownloadTask) =
        query.isEmpty() || task.title.contains(query, true) || task.url.contains(query, true)

    val active = tasks.filter { match(it) && it.status != DownloadStatus.COMPLETED }
    val done = tasks.filter { match(it) && it.status == DownloadStatus.COMPLETED }
    var activeOpen by remember { mutableStateOf(true) }
    var doneOpen by remember { mutableStateOf(true) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.gap)
            .padding(top = Dimens.gap, bottom = 18.dp),
    ) {
        DashProgressCard()
        if (tasks.isEmpty()) {
            SetCard {
                SetTitle("Downloads")
                Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp)) {
                    Text("Nothing queued yet", color = LocalTokens.current.sub, fontSize = 12.sp)
                }
            }
            return@Column
        }

        if (active.isNotEmpty()) {
            SetCard {
                GroupHead(
                    title = "Queue",
                    badge = active.count { it.status == DownloadStatus.RUNNING }.toString() +
                        " / " + active.size + " active",
                    open = activeOpen,
                    onToggle = { activeOpen = !activeOpen },
                )
                if (activeOpen) {
                    active.forEach { task ->
                        key(task.id) { DownloadRow(vm, task) }
                    }
                }
            }
        }

        if (done.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            SetCard {
                GroupHead(
                    title = "Completed",
                    badge = done.size.toString() + " files",
                    open = doneOpen,
                    onToggle = { doneOpen = !doneOpen },
                )
                if (doneOpen) {
                    done.forEach { task ->
                        key(task.id) { DownloadRow(vm, task) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(vm: MainViewModel, task: DownloadTask) {
    val onPrimary: () -> Unit = {
        when (task.status) {
            DownloadStatus.RUNNING -> vm.pauseDownload(task.id)
            DownloadStatus.PAUSED, DownloadStatus.QUEUED -> vm.resumeDownload(task.id)
            DownloadStatus.FAILED -> vm.retryDownload(task.id)
            else -> vm.playDownload(task)
        }
    }
    val onCancel: () -> Unit = { vm.cancelDownload(task.id) }
    val t = LocalTokens.current
    val icon = when (task.status) {
        DownloadStatus.COMPLETED -> Icons.Rounded.DownloadDone
        DownloadStatus.RUNNING -> Icons.Rounded.Download
        DownloadStatus.FAILED -> Icons.Rounded.Error
        DownloadStatus.PAUSED -> Icons.Rounded.Pause
        else -> Icons.Rounded.Schedule
    }
    val primaryIcon = when (task.status) {
        DownloadStatus.RUNNING -> Icons.Rounded.Pause
        DownloadStatus.PAUSED, DownloadStatus.QUEUED -> Icons.Rounded.PlayArrow
        DownloadStatus.FAILED -> Icons.Rounded.Refresh
        else -> Icons.Rounded.PlayArrow
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp).heightIn(min = Dimens.rowMinHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            null,
            tint = when (task.status) {
                DownloadStatus.COMPLETED -> t.p1
                DownloadStatus.FAILED -> t.err
                else -> t.sub
            },
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                task.title,
                color = t.tx,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                downloadSubtitle(task),
                color = if (task.status == DownloadStatus.FAILED || !task.error.isNullOrBlank()) t.err else t.sub,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.PAUSED) {
                Spacer(Modifier.height(6.dp))
                ProgressTrack(task.progress)
            }
        }
        Spacer(Modifier.width(6.dp))
        SmallIconButton(primaryIcon, "Download action", onClick = onPrimary)
        if (task.status != DownloadStatus.COMPLETED) {
            SmallIconButton(Icons.Rounded.Close, "Cancel download", onClick = onCancel)
        }
    }
}

@Composable
private fun GroupHead(title: String, badge: String, open: Boolean, onToggle: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onToggle)
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = t.p1, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Badge(badge)
        Spacer(Modifier.width(8.dp))
        Text(if (open) "\u2193" else "\u2192", color = t.p1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SettingsPage(vm: MainViewModel, s: MainUiState) {
    val t = LocalTokens.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.gap)
            .padding(top = Dimens.gap, bottom = 18.dp),
    ) {
        SetCard {
            SetTitle("Player Defaults")
            SettingsRow(
                icon = Icons.Rounded.AspectRatio,
                title = "Scale Mode",
                subtitle = "Fill - Fit - Zoom",
                badge = vm.currentScaleMode(),
                onClick = { vm.cycleScaleMode() },
            )
            SettingsRow(
                icon = if (s.day) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                title = "Theme",
                subtitle = if (s.day) "Switch to night mode" else "Switch to day mode",
                badge = if (s.day) "Day" else "Night",
                onClick = { vm.toggleDay() },
            )
            SettingsRow(
                icon = Icons.Rounded.PictureInPictureAlt,
                title = "Floating PiP",
                subtitle = "SYSTEM_ALERT_WINDOW",
                badge = if (vm.canDrawOverlays()) "On" else "Off",
                onClick = { vm.openOverlaySettings() },
            )
        }
        Spacer(Modifier.height(10.dp))
        OstoraSettingsCard(vm, s)
        Spacer(Modifier.height(10.dp))
        SetCard {
            SetTitle("Storage")
            SettingsRow(
                icon = Icons.Rounded.Storage,
                title = "Media Cache",
                subtitle = "250 MB SimpleCache" + if (s.cacheSize.isBlank()) "" else " - " + s.cacheSize,
                badge = "Clear",
                onClick = { vm.clearMediaCache() },
            )
            SettingsRow(
                icon = Icons.Rounded.DeleteSweep,
                title = "History",
                subtitle = "Watched streams and presets",
                badge = "Clear",
                danger = true,
                onClick = { vm.askClearHistory() },
            )
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
            Text("vplyr 2.3.7", color = t.sub.copy(alpha = 0.7f), fontSize = 11.sp)
        }
    }
}

@Composable
private fun OstoraSettingsCard(vm: MainViewModel, s: MainUiState) {
    var showKey by remember { mutableStateOf(false) }
    var showIv by remember { mutableStateOf(false) }
    SetCard {
        SetTitle("الأسطورة")
        FieldRow(
            icon = Icons.Rounded.Link,
            label = "BASE",
            value = s.ostoraBase,
            onValueChange = { vm.setOstoraField(OstoraField.BASE, it) },
            placeholder = "https://…/api/v6.2",
            keyboardType = KeyboardType.Uri,
            error = s.ostoraBaseError,
        )
        FieldRow(
            icon = Icons.Rounded.Devices,
            label = "UA",
            value = s.ostoraUa,
            onValueChange = { vm.setOstoraField(OstoraField.UA, it) },
            placeholder = "ostora-5.5",
            error = s.ostoraUaError,
        )
        FieldRow(
            icon = Icons.Rounded.Key,
            label = "AES_KEY",
            value = s.ostoraAesKey,
            onValueChange = { vm.setOstoraField(OstoraField.AES_KEY, it) },
            placeholder = "64 hex",
            error = s.ostoraAesKeyError,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailing = {
                SmallIconButton(
                    if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    if (showKey) "Hide AES_KEY" else "Show AES_KEY",
                ) { showKey = !showKey }
            },
        )
        FieldRow(
            icon = Icons.Rounded.Fingerprint,
            label = "AES_IV",
            value = s.ostoraAesIv,
            onValueChange = { vm.setOstoraField(OstoraField.AES_IV, it) },
            placeholder = "32 hex",
            error = s.ostoraAesIvError,
            visualTransformation = if (showIv) VisualTransformation.None else PasswordVisualTransformation(),
            trailing = {
                SmallIconButton(
                    if (showIv) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    if (showIv) "Hide AES_IV" else "Show AES_IV",
                ) { showIv = !showIv }
            },
        )
        SettingsRow(
            icon = Icons.Rounded.Refresh,
            title = "إعادة القيم الافتراضية",
            subtitle = "BASE / UA / AES_KEY / AES_IV",
            badge = "Reset",
            onClick = { vm.resetOstora() },
        )
    }
}

@Composable
private fun SettingsRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badge: String,
    onClick: () -> Unit,
    danger: Boolean = false,
) {
    val t = LocalTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp)
            .heightIn(min = Dimens.rowMinHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (danger) t.err else t.sub, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (danger) t.err else t.tx,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Text(subtitle, color = t.sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Badge(badge)
    }
}

// ------------------------------------------------------------------ components

@Composable
private fun SetCard(content: @Composable () -> Unit) {
    val t = LocalTokens.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.cardRadius))
            .background(t.card)
            .border(1.dp, t.bd, RoundedCornerShape(Dimens.cardRadius)),
    ) {
        content()
    }
}

@Composable
private fun SetTitle(text: String) {
    Text(
        text = text,
        color = LocalTokens.current.p1,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun FieldRow(
    icon: ImageVector,
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    error: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    val t = LocalTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Dimens.rowMinHeight)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = t.sub, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = t.sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(color = t.tx, fontSize = 13.5.sp),
                cursorBrush = SolidColor(t.p1),
                visualTransformation = visualTransformation,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                placeholder,
                                color = t.sub.copy(alpha = 0.5f),
                                fontSize = 13.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            if (error != null) {
                Spacer(Modifier.height(2.dp))
                Text(error, color = t.err, fontSize = 11.sp, maxLines = 2)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

@Composable
private fun GlassButton(
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    background: Color? = null,
    borderColor: Color? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = tween(340, easing = EaseOutStrong),
        label = "press",
    )
    Row(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(Dimens.buttonRadius))
            .background(background ?: t.surf)
            .border(1.dp, borderColor ?: t.bd, RoundedCornerShape(Dimens.buttonRadius))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        content = content,
    )
}

@Composable
private fun DrmPill(label: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val t = LocalTokens.current
    Box(
        modifier
            .height(30.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) t.pill else t.hv)
            .border(1.dp, if (active) t.p1.copy(alpha = 0.32f) else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (active) t.p1 else t.tab,
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallIconButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) t.pill else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = if (pressed) t.p1 else t.sub, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun Badge(text: String) {
    val t = LocalTokens.current
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(t.pill)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Text(text, color = t.p1, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun ProgressTrack(progress: Float) {
    val t = LocalTokens.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(t.hv),
    ) {
        Box(
            Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .fillMaxHeight()
                .clip(RoundedCornerShape(2.dp))
                .background(t.p1),
        )
    }
}

@Composable
private fun MenuOverlay(
    vm: MainViewModel,
    s: MainUiState,
    actsTop: Dp,
    hazeState: HazeState,
    onExitFinished: () -> Unit,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    var menuWidthPx by remember { mutableIntStateOf(0) }
    var menuHeightPx by remember { mutableIntStateOf(0) }
    // Enter: transform .32s var(--sp), opacity .2s, from the actions pill's
    // own size (74x40) at transform-origin top right, positioned so the
    // menu's top-right corner sits on the pill's top-right corner.
    // Exit: transform .22s var(--o), opacity .16s, back into the pill.
    val anim by animateFloatAsState(
        targetValue = if (s.menuOpen) 1f else 0f,
        animationSpec = if (s.menuOpen) tween(320, easing = EaseSpring)
            else tween(220, easing = EaseStandard),
        label = "menuTransform",
    )
    val alpha by animateFloatAsState(
        targetValue = if (s.menuOpen) 1f else 0f,
        animationSpec = tween(if (s.menuOpen) 200 else 160),
        label = "menuAlpha",
    )
    val bgAlpha by animateFloatAsState(
        targetValue = if (s.menuOpen) 1f else 0f,
        animationSpec = tween(220),
        label = "menuBg",
    )
    LaunchedEffect(s.menuOpen, anim) {
        if (!s.menuOpen && anim == 0f) onExitFinished()
    }
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(t.bgDim.copy(alpha = t.bgDim.alpha * bgAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = s.menuOpen,
                ) {
                    vm.closeMenu()
                },
        )
        Column(
            Modifier
                .align(Alignment.TopEnd)
                // Reference .menu is content-width (nowrap items); without
                // this the fillMaxWidth rows stretch it across the screen.
                .width(IntrinsicSize.Max)
                .padding(top = actsTop, end = Dimens.gap)
                .onSizeChanged { menuWidthPx = it.width; menuHeightPx = it.height }
                .graphicsLayer {
                    this.alpha = alpha
                    val startX = if (menuWidthPx > 0) {
                        with(density) { 74.dp.toPx() } / menuWidthPx
                    } else 0.45f
                    val startY = if (menuHeightPx > 0) {
                        with(density) { 40.dp.toPx() } / menuHeightPx
                    } else 0.3f
                    scaleX = startX + (1f - startX) * anim
                    scaleY = startY + (1f - startY) * anim
                    transformOrigin = TransformOrigin(1f, 0f)
                }
                .surf(t, Dimens.menuRadius, hazeState),
        ) {
            MenuItem(
                icon = if (s.day) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                label = if (s.day) "Night Mode" else "Day Mode",
                index = 0,
                entered = s.menuOpen,
            ) { vm.toggleDay() }
            Box(Modifier.fillMaxWidth().height(Dimens.gap).background(t.gapBg))
            MenuItem(Icons.Rounded.Settings, "Settings", index = 2, entered = s.menuOpen) {
                vm.openSettings()
            }
            MenuItem(
                Icons.Rounded.DeleteSweep, "Clear History",
                danger = true, index = 3, entered = s.menuOpen,
            ) { vm.askClearHistory() }
        }
    }
}

@Composable
private fun MenuItem(
    icon: ImageVector,
    label: String,
    danger: Boolean = false,
    index: Int = 0,
    entered: Boolean = true,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // .mitem stagger: delay calc(var(--i)*30ms + 40ms), opacity .2s,
    // transform .26s var(--e) from translateY(-6px) scale(.97).
    val itemAnim by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = if (entered) {
            tween(260, delayMillis = index * 30 + 40, easing = EaseOutStrong)
        } else {
            tween(140, easing = EaseStandard)
        },
        label = "menuItem",
    )
    val bg by animateColorAsState(
        targetValue = if (pressed) t.pill else Color.Transparent,
        animationSpec = tween(180), label = "mitemBg",
    )
    val fg by animateColorAsState(
        targetValue = when {
            danger -> t.err
            pressed -> t.p1
            else -> t.tab
        },
        animationSpec = tween(180), label = "mitemFg",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = itemAnim
                translationY = with(density) { (-6).dp.toPx() } * (1f - itemAnim)
                val k = 0.97f + 0.03f * itemAnim
                scaleX = k
                scaleY = k
            }
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon, null,
            tint = if (danger) t.err else if (pressed) t.p1 else t.sub,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            color = fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun ConfirmDialog(onCancel: () -> Unit, onConfirm: () -> Unit) {
    val t = LocalTokens.current
    Box(
        Modifier
            .fillMaxSize()
            .background(t.bgDim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onCancel() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(24.dp)
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(t.card)
                .border(1.dp, t.bd, RoundedCornerShape(18.dp))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 14.dp),
        ) {
            Text("Clear history?", color = t.tx, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Do you want to remove all watched streams and presets from history?",
                color = t.sub,
                fontSize = 13.5.sp,
            )
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GlassButton(modifier = Modifier.height(34.dp), onClick = onCancel) {
                    Text("Cancel", color = t.tx, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(8.dp))
                GlassButton(
                    modifier = Modifier.height(34.dp),
                    onClick = onConfirm,
                    background = t.err.copy(alpha = 0.14f),
                    borderColor = t.err.copy(alpha = 0.28f),
                ) {
                    Text("Clear", color = t.err, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private fun askNotificationPermission(
    context: android.content.Context,
    launcher: androidx.activity.result.ActivityResultLauncher<String>,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val granted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
    if (!granted) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
}

// --------------------------------------------------------------------- helpers

private fun clock(ms: Long): String {
    val totalSeconds = (ms / 1000).toInt()
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val sec = totalSeconds % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
    } else {
        String.format(Locale.US, "%d:%02d", m, sec)
    }
}

private fun historySubtitle(entry: HistoryEntry): String {
    val parts = ArrayList<String>()
    if (entry.durationMs > 0 && entry.positionMs > 0) {
        parts.add(clock(entry.positionMs) + " / " + clock(entry.durationMs))
    }
    parts.add(relativeTime(entry.updatedAt))
    if (entry.referer.isNotBlank() || entry.origin.isNotBlank()) parts.add("Referer and Origin saved")
    return parts.joinToString(" - ")
}

private fun relativeTime(ts: Long): String {
    if (ts <= 0) return "Just now"
    val diff = System.currentTimeMillis() - ts
    val minutes = diff / 60_000L
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> minutes.toString() + "m ago"
        minutes < 60 * 24 -> (minutes / 60).toString() + "h ago"
        minutes < 60 * 48 -> "Yesterday"
        else -> (minutes / (60 * 24)).toString() + "d ago"
    }
}

private fun bytes(value: Long): String {
    if (value <= 0) return "0 B"
    val kb = value / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

/**
 * The download sheet, integrated with the app's Download button: episode
 * first (series links), then quality, then audio, then subtitles, then
 * Download. ClearKey DASH and Media3 streams share this same sheet.
 */
@Composable
private fun DownloadOptionsSheet(vm: MainViewModel, pending: MainViewModel.PendingDownload) {
    val t = LocalTokens.current
    val options = pending.options
    val selection = pending.selection
    val steps = buildList {
        if (pending.episodesLoading || pending.episodes.isNotEmpty()) add("Episode")
        if (options.video.isNotEmpty()) add("Quality")
        if (options.audio.isNotEmpty()) add("Audio")
        if (options.text.isNotEmpty()) add("Subtitles")
    }
    val stepIndex = pending.step.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
    val step = steps.getOrNull(stepIndex)
    val isLast = stepIndex >= steps.size - 1
    Box(
        Modifier
            .fillMaxSize()
            .background(t.sh)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                vm.dismissDownloadOptions()
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .background(t.card)
                .border(1.dp, t.bd, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .navigationBarsPadding()
                .padding(horizontal = Dimens.gap)
                .padding(top = 14.dp, bottom = 14.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Text(
                "Download" + if (step != null) " - " + step else "",
                color = t.tx,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                pending.task.title,
                color = t.sub,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (steps.size > 1) {
                Text(
                    steps.joinToString("  >  "),
                    color = t.sub,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            when {
                pending.episodesLoading && step == "Episode" -> Text(
                    "Reading episodes...",
                    color = t.sub, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 14.dp),
                )
                pending.resolving && options.video.isEmpty() && options.audio.isEmpty() -> Text(
                    "Reading available tracks...",
                    color = t.sub, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 14.dp),
                )
                step == "Episode" -> OptionSection("Episode") {
                    pending.episodes.take(80).forEachIndexed { index, episode ->
                        OptionRow(
                            label = episode.label,
                            detail = "",
                            selected = pending.episodeIndex == index,
                            onClick = { vm.selectEpisode(index) },
                        )
                    }
                }
                step == "Quality" -> OptionSection("Quality") {
                    options.video.forEachIndexed { index, choice ->
                        OptionRow(
                            label = choice.label,
                            detail = choice.detail,
                            selected = selection.video == index,
                            onClick = { vm.selectVideo(index) },
                        )
                    }
                }
                step == "Audio" -> OptionSection("Audio") {
                    options.audio.forEachIndexed { index, choice ->
                        OptionRow(
                            label = choice.label,
                            detail = choice.detail,
                            selected = selection.audio == index,
                            onClick = { vm.selectAudio(index) },
                        )
                    }
                }
                step == "Subtitles" -> OptionSection("Subtitles") {
                    OptionRow(
                        label = "Off",
                        detail = "",
                        selected = selection.text < 0,
                        onClick = { vm.selectSubtitle(-1) },
                    )
                    options.text.forEachIndexed { index, choice ->
                        OptionRow(
                            label = choice.label,
                            detail = choice.detail,
                            selected = selection.text == index,
                            onClick = { vm.selectSubtitle(index) },
                        )
                    }
                }
            }
            pending.episodeError?.let { message ->
                Text(
                    message,
                    color = t.err,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
            if (pending.resolving && step == "Episode" && !pending.episodesLoading) {
                Text(
                    "Resolving the stream...",
                    color = t.sub, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(t.bg)
                        .border(1.dp, t.bd, RoundedCornerShape(10.dp))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            if (stepIndex > 0) vm.backDownloadStep() else vm.dismissDownloadOptions()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (stepIndex > 0) "Back" else "Cancel",
                        color = t.sub, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    )
                }
                Box(
                    Modifier
                        .weight(1.4f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(t.pill)
                        .border(1.dp, t.bd, RoundedCornerShape(10.dp))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            when {
                                pending.episodesLoading || pending.resolving -> Unit
                                step == "Episode" -> vm.confirmPendingDownload()
                                !isLast -> vm.nextDownloadStep()
                                else -> vm.confirmPendingDownload()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            pending.episodesLoading || pending.resolving -> "Please wait"
                            isLast -> "Download"
                            else -> "Next"
                        },
                        color = t.p1, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun OptionSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    val t = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Text(
            title.uppercase(),
            color = t.sub,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp,
        )
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun OptionRow(label: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) t.pill else t.bg)
            .border(1.dp, if (selected) t.p1.copy(alpha = 0.35f) else t.bd, RoundedCornerShape(11.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (selected) t.tx else t.sub,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (detail.isNotBlank()) {
            Text(detail, color = t.sub, fontSize = 11.sp)
        }
    }
}

private fun downloadSubtitle(task: DownloadTask): String {
    val size = if (task.totalBytes > 0) {
        bytes(task.downloadedBytes) + " / " + bytes(task.totalBytes)
    } else {
        bytes(task.downloadedBytes)
    }
    return when (task.status) {
        DownloadStatus.COMPLETED -> bytes(task.totalBytes.coerceAtLeast(task.downloadedBytes)) + " - Completed"
        DownloadStatus.RUNNING -> {
            val pct = (task.progress * 100).roundToInt()
            if (!task.error.isNullOrBlank()) {
                task.error
            } else {
                size + " - " + pct.toString() + "% - " + bytes(task.speedBps) + "/s" +
                    (if (task.media3State.isNotBlank()) " - " + task.media3State else "")
            }
        }
        DownloadStatus.PAUSED -> if (task.error.isNullOrBlank()) {
            size + " - Paused" + (if (task.media3State.isNotBlank()) " - " + task.media3State else "")
        } else {
            task.error
        }
        DownloadStatus.QUEUED -> if (task.error.isNullOrBlank()) "Queued" else task.error
        DownloadStatus.FAILED -> "Failed - " + (task.error ?: "unknown error")
        DownloadStatus.CANCELED -> "Cancelled"
    }
}
