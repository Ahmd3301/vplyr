package com.vplyr.main

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import com.vplyr.R
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import com.vplyr.download.DownloadStatus
import com.vplyr.download.DownloadTask
import com.vplyr.history.HistoryEntry
import java.util.Locale
import android.Manifest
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
/**
 * The design's surface recipe, shared by every floating panel: the 0 8 24 drop
 * shadow, the translucent fill, the 1dp hairline border, and the inset 1dp top
 * rim that gives the glass its lit edge. Compose has no single equivalent of
 * `box-shadow: 0 8px 24px X, inset 0 1px 0 Y`, so the drop shadow comes from
 * [shadow] and the rim is drawn on top of the clipped content.
 */
private fun Modifier.surfPanel(
    shape: Shape,
    fill: Color,
    border: Color,
    shadow: Color,
    rim: Color,
    elevation: Dp = 24.dp,
): Modifier = this
    .shadow(elevation = elevation, shape = shape, clip = false, ambientColor = shadow, spotColor = shadow)
    .clip(shape)
    .background(fill)
    .border(1.dp, border, shape)
    .drawWithContent {
        drawContent()
        val h = 1.dp.toPx()
        drawLine(rim, Offset(0f, h / 2f), Offset(size.width, h / 2f), strokeWidth = h)
    }

/** Material Symbols Rounded, subset to the glyphs this screen draws. */
private val SymbolFont = FontFamily(Font(R.font.material_symbols_rounded))

/**
 * One Material Symbols glyph. The design loads the Symbols webfont and sets
 * `FILL 1, wght 500, opsz 24`; the bundled font is instanced at exactly those
 * axes, so this draws the same shape the HTML draws.
 */
@Composable
private fun SymbolIcon(glyph: String, size: Dp, tint: Color) {
    val sp = with(LocalDensity.current) { size.toSp() }
    // The Symbols ink rides below the centre of its line box by about 11.5% of
    // the em; measured at +2.1dp on an 18dp glyph, so lift by that much.
    Box(Modifier.size(size).offset(y = size * -0.115f), contentAlignment = Alignment.Center) {
        Text(
            text = glyph,
            color = tint,
            fontFamily = SymbolFont,
            fontSize = sp,
            lineHeight = sp,
            maxLines = 1,
            style = TextStyle(
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.Both,
                ),
            ),
        )
    }
}

@Composable
fun MainScreen(vm: MainViewModel) {
    val state by vm.ui.collectAsState()
    val tokens = if (state.day) DayTokens else NightTokens
    CompositionLocalProvider(LocalTokens provides tokens) {
        MainContent(vm, state)
    }
}

@Composable
private fun MainContent(vm: MainViewModel, s: MainUiState) {
    val t = LocalTokens.current
    var headerHeight by remember { mutableStateOf(0.dp) }
    var actionsTop by remember { mutableStateOf(0.dp) }
    // The design's menu grows out of the More button and collapses back into it:
    // .32s on the way out with the spring curve, .22s on the way back. The same
    // value drives the actions pill's .morph (fade + .92 scale) while it is open.
    val menuAnim = remember { Animatable(0f) }
    LaunchedEffect(s.menuOpen) {
        if (s.menuOpen) {
            menuAnim.animateTo(1f, tween(320, easing = EaseSpring))
        } else {
            menuAnim.animateTo(0f, tween(220, easing = EaseOutStrong))
        }
    }
    val pagerState = rememberPagerState(initialPage = s.tab) { 3 }

    LaunchedEffect(s.tab) {
        if (!pagerState.isScrollInProgress && pagerState.currentPage != s.tab) {
            pagerState.animateScrollToPage(s.tab)
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { page ->
            if (page != vm.ui.value.tab) vm.setTab(page)
        }
    }

    Box(Modifier.fillMaxSize().background(t.bg)) {
        Box(Modifier.fillMaxSize()) {
            if (s.settingsOpen) {
                SettingsPage(vm, s, topPad = headerHeight + Dimens.gap)
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    when (page) {
                        0 -> StreamPage(vm, s, topPad = headerHeight + Dimens.gap)
                        1 -> HistoryPage(vm, s, topPad = headerHeight + Dimens.gap)
                        else -> DownloadPage(vm, s, topPad = headerHeight + Dimens.gap)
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
            onHeight = { headerHeight = it },
            menuProgress = menuAnim.value,
            onActionsTop = { actionsTop = it },
        )

        s.message?.let { message ->
            MessagePill(message) { vm.clearMessage() }
        }

        MenuHost(vm, s, topOffset = actionsTop, progress = menuAnim.value)
        if (s.confirmClearOpen) {
            ConfirmDialog(
                onCancel = { vm.dismissClearHistory() },
                onConfirm = { vm.confirmClearHistory() },
            )
        }
    }
}

@Composable
private fun Header(
    vm: MainViewModel,
    s: MainUiState,
    pagerState: PagerState,
    onHeight: (Dp) -> Unit,
    menuProgress: Float,
    onActionsTop: (Dp) -> Unit,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    var measured by remember { mutableStateOf(0.dp) }
    Box(Modifier.fillMaxWidth()) {
        // Scrim: the design's four-stop vertical fade under the floating header.
        // Its height is the measured header bottom plus one gap, inset by the
        // same gap on each side, exactly like .hdr::before.
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.gap)
                .height(
                    if (measured > 0.dp) measured + Dimens.gap
                    else if (s.settingsOpen) 78.dp else 120.dp,
                )
                .background(
                    Brush.verticalGradient(
                        0f to t.scrim.copy(alpha = 0.95f),
                        0.52f to t.scrim.copy(alpha = 0.85f),
                        0.78f to t.scrim.copy(alpha = 0.45f),
                        1f to Color.Transparent,
                    ),
                ),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    val h = with(density) { coords.size.height.toDp() }
                    measured = h
                    onHeight(h)
                }
                .statusBarsPadding()
                .padding(horizontal = Dimens.gap)
                .padding(top = Dimens.headerTop),
        ) {
            Stage(vm, s, menuProgress, onActionsTop)
            if (!s.settingsOpen) {
                Spacer(Modifier.height(Dimens.gap))
                TabBar(vm, s, pagerState)
            }
        }
    }
}

@Composable
private fun Stage(
    vm: MainViewModel,
    s: MainUiState,
    menuProgress: Float,
    onActionsTop: (Dp) -> Unit,
) {
    val morph by animateFloatAsState(
        targetValue = if (s.searchOpen) 1f else 0f,
        animationSpec = tween(260, easing = EaseStandard),
        label = "searchMorph",
    )
    Box(Modifier.fillMaxWidth().height(Dimens.pillHeight)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(Dimens.pillHeight)
                .graphicsLayer {
                    alpha = 1f - morph
                    val k = 1f - 0.06f * morph
                    scaleX = k
                    scaleY = k
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BrandPill(vm, s)
            if (!s.settingsOpen) {
                ActionsPill(vm, s, menuProgress, onActionsTop)
            }
        }
        if (morph > 0.01f) {
            SearchBar(vm, s, morph)
        }
    }
}

@Composable
private fun BrandPill(vm: MainViewModel, s: MainUiState) {
    val t = LocalTokens.current
    val back = s.settingsOpen
    Row(
        Modifier
            .height(Dimens.pillHeight)
            .surfPanel(RoundedCornerShape(20.dp), t.surf, t.bd, t.sh, t.rim)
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
                .padding(
                    start = if (back) 0.dp else 12.dp,
                    end = if (back) 0.dp else 14.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (back) {
                Icon(
                    imageVector = Icons.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = t.p1,
                    modifier = Modifier.size(18.dp),
                )
            } else {
                SymbolIcon("\uE1C4", 18.dp, t.p1)
            }
            if (!back) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Video Player",
                    color = t.p1,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.offset(y = (-1.1).dp),
                    style = TextStyle(
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.Both,
                        ),
                    ),
                )
            }
        }
    }
}

@Composable
private fun ActionsPill(
    vm: MainViewModel,
    s: MainUiState,
    menuProgress: Float,
    onActionsTop: (Dp) -> Unit,
) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    Row(
        Modifier
            .width(74.dp)
            .height(Dimens.pillHeight)
            .onGloballyPositioned { coords ->
                onActionsTop(with(density) { coords.boundsInRoot().top.toDp() })
            }
            .graphicsLayer {
                // .acts.morph: the pill fades and shrinks as the menu takes over
                alpha = 1f - menuProgress
                val k = 1f - 0.08f * menuProgress
                scaleX = k
                scaleY = k
            }
            .surfPanel(RoundedCornerShape(20.dp), t.surf, t.bd, t.sh, t.rim)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        CircleIconButton(Icons.Rounded.Search, "Search", enabled = !s.searchOpen, glyph = "\uEF7A") { vm.openSearch() }
        CircleIconButton(Icons.Rounded.MoreVert, "More", enabled = !s.searchOpen, glyph = "\uE5D4") { vm.toggleMenu() }
    }
}

@Composable
private fun SearchBar(vm: MainViewModel, s: MainUiState, morph: Float) {
    val t = LocalTokens.current
    val focus = LocalFocusManager.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(Dimens.pillHeight)
            .graphicsLayer {
                alpha = morph
                scaleX = 0.72f + 0.28f * morph
                scaleY = 0.88f + 0.12f * morph
                transformOrigin = TransformOrigin(1f - 54.dp.toPx() / size.width.coerceAtLeast(1f), 0.5f)
            }
            .surfPanel(RoundedCornerShape(20.dp), t.surf, t.bd, t.sh, t.rim)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Search, null, tint = t.sub, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(4.dp))
        BasicTextField(
            value = s.searchQuery,
            onValueChange = { vm.setSearchQuery(it) },
            singleLine = true,
            textStyle = TextStyle(color = t.tx, fontSize = 15.sp),
            cursorBrush = SolidColor(t.p1),
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (s.searchQuery.isEmpty()) {
                        Text("Search streams...", color = t.sub.copy(alpha = 0.7f), fontSize = 15.sp)
                    }
                    inner()
                }
            },
        )
        CircleIconButton(Icons.Rounded.Close, "Close search", enabled = true, glyph = "\uE5CD") {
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
    glyph: String? = null,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(if (pressed) t.pill else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (glyph != null) SymbolIcon(glyph, 18.dp, if (pressed) t.p1 else t.sub)
        else Icon(icon, label, tint = if (pressed) t.p1 else t.sub, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun TabBar(vm: MainViewModel, s: MainUiState, pagerState: PagerState) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    val labels = listOf("Stream", "History", "Download")
    var bounds by remember { mutableStateOf(listOf<androidx.compose.ui.geometry.Rect>()) }
    // The design's bar is 34px with a 1px hairline and 3px padding, so the
    // pill sits 4px in from every outer edge and is 26px tall. Measured from
    // the reference DOM: bar 32..468 x 62..96, pill 36..172 x 66..92.
    val pillInset = 4.dp

    Box(
        Modifier
            .fillMaxWidth()
            .height(Dimens.tabBarHeight)
            .surfPanel(RoundedCornerShape(17.dp), t.surf, t.bd, t.sh, t.rim),
    ) {
        // Sliding indicator. The pager position is read inside the draw phase
        // only, so a swipe moves the pill without recomposing the screen on
        // every pixel of drag.
        if (bounds.size == 3) {
            val base = remember(bounds) { bounds.maxOf { it.width } }
            val leftState = remember(pagerState, bounds) {
                derivedStateOf {
                    val at = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f)
                    val i0 = at.toInt().coerceIn(0, 2)
                    val i1 = (i0 + 1).coerceAtMost(2)
                    bounds[i0].left + (bounds[i1].left - bounds[i0].left) * (at - i0)
                }
            }
            val widthState = remember(pagerState, bounds) {
                derivedStateOf {
                    val at = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f)
                    val i0 = at.toInt().coerceIn(0, 2)
                    val i1 = (i0 + 1).coerceAtMost(2)
                    bounds[i0].width + (bounds[i1].width - bounds[i0].width) * (at - i0)
                }
            }
            Box(
                Modifier
                    .width(with(density) { base.toDp() })
                    .fillMaxHeight()
                    .padding(vertical = pillInset)
                    .graphicsLayer {
                        translationX = leftState.value + with(density) { pillInset.toPx() }
                        scaleX = if (base > 0f) widthState.value / base else 1f
                        transformOrigin = TransformOrigin(0f, 0.5f)
                    }
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.pill),
            )
        }
        Row(
            Modifier.fillMaxSize().padding(horizontal = pillInset),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            labels.forEachIndexed { index, label ->
                val active = s.tab == index
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .onGloballyPositioned { coords ->
                            val rect = coords.boundsInParent()
                            bounds = bounds.toMutableList().also {
                                while (it.size <= index) it.add(rect)
                                it[index] = rect
                            }
                        }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            vm.setTab(index)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (active) t.p1 else t.tab,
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
private fun StreamPage(vm: MainViewModel, s: MainUiState, topPad: Dp = Dimens.gap) {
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
            .padding(top = topPad, bottom = 18.dp),
    ) {
        SetCard {
            SetTitle("Stream")
            FieldRow(
                icon = Icons.Rounded.Title,
                glyph = "\uE264",
                label = "Title (Optional)",
                value = s.title,
                onValueChange = { vm.setField(Field.Title, it) },
                placeholder = "Stream name",
            )
            FieldRow(
                icon = Icons.Rounded.Link,
                glyph = "\uE250",
                label = if (s.resumingFromMs > 0) "Stream URL - resumes at " + clock(s.resumingFromMs) else "Stream URL",
                value = s.url,
                onValueChange = { vm.setField(Field.Url, it) },
                placeholder = "MP4, M3U8, MPD...",
                keyboardType = KeyboardType.Uri,
                isLast = true,
                trailing = {
                    SmallIconButton(Icons.Rounded.ContentPaste, "Paste", glyph = "\uE14F") {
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
                glyph = "\uE326",
                label = "User-Agent",
                value = s.userAgent,
                onValueChange = { vm.setField(Field.UserAgent, it) },
                placeholder = "Mozilla/5.0...",
            )
            FieldRow(
                icon = Icons.Rounded.Public,
                glyph = "\uE80B",
                label = "Referer",
                value = s.referer,
                onValueChange = { vm.setField(Field.Referer, it) },
                placeholder = "https://site.com/",
                keyboardType = KeyboardType.Uri,
            )
            FieldRow(
                icon = Icons.Rounded.Language,
                glyph = "\uEA07",
                label = "Origin",
                value = s.origin,
                onValueChange = { vm.setField(Field.Origin, it) },
                placeholder = "https://site.com",
                keyboardType = KeyboardType.Uri,
            )
            FieldRow(
                icon = Icons.Rounded.Tune,
                glyph = "\uE429",
                label = "Extra Headers",
                value = s.extraHeaders,
                onValueChange = { vm.setField(Field.ExtraHeaders, it) },
                placeholder = "Authorization: Bearer ... ; Cookie: ...",
                isLast = true,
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
                        onClick = { vm.setDrm(kind) },
                    )
                }
            }
            when (s.drm) {
                DrmKind.CLEARKEY -> {
                    FieldRow(
                        icon = Icons.Rounded.Key,
                        glyph = "\uE73C",
                        label = "Key",
                        value = s.drmKey,
                        onValueChange = { vm.setField(Field.DrmKey, it) },
                        placeholder = "Hex or Base64 key",
                    )
                    FieldRow(
                        icon = Icons.Rounded.Fingerprint,
                        glyph = "\uE90D",
                        label = "KID",
                        value = s.drmKid,
                        onValueChange = { vm.setField(Field.DrmKid, it) },
                        placeholder = "Hex or Base64 KID",
                        isLast = true,
                    )
                }
                DrmKind.PLAYREADY, DrmKind.WIDEVINE -> {
                    FieldRow(
                        icon = Icons.Rounded.VerifiedUser,
                        glyph = "\uF013",
                        label = "License Server URL",
                        value = s.licenseUrl,
                        onValueChange = { vm.setField(Field.LicenseUrl, it) },
                        placeholder = "https://license.example.com/...",
                        keyboardType = KeyboardType.Uri,
                        isLast = true,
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
                SymbolIcon("\uE037", 18.dp, LocalTokens.current.p1)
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
                SymbolIcon("\uF090", 18.dp, LocalTokens.current.tx)
                Spacer(Modifier.width(6.dp))
                Text("Download", color = LocalTokens.current.tx, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun HistoryPage(vm: MainViewModel, s: MainUiState, topPad: Dp = Dimens.gap) {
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
            .padding(top = topPad, bottom = 18.dp),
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

@Composable
private fun DownloadPage(vm: MainViewModel, s: MainUiState, topPad: Dp = Dimens.gap) {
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
            .padding(top = topPad, bottom = 18.dp),
    ) {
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
private fun SettingsPage(vm: MainViewModel, s: MainUiState, topPad: Dp = Dimens.gap) {
    val t = LocalTokens.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.gap)
            .padding(top = topPad, bottom = 18.dp),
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
        SetCard {
            SetTitle("الأسطورة")
            FieldRow(
                icon = Icons.Rounded.Public,
                label = "BASE",
                value = s.ostoraBase,
                onValueChange = { vm.setField(Field.OstoraBase, it) },
                placeholder = "https://.../api/v6.2",
                keyboardType = KeyboardType.Uri,
            )
            FieldRow(
                icon = Icons.Rounded.Devices,
                label = "UA",
                value = s.ostoraUa,
                onValueChange = { vm.setField(Field.OstoraUa, it) },
                placeholder = "ostora-5.5",
            )
            FieldRow(
                icon = Icons.Rounded.Key,
                label = "AES_KEY",
                value = s.ostoraKey,
                onValueChange = { vm.setField(Field.OstoraKey, it) },
                placeholder = "64 hex characters",
            )
            FieldRow(
                icon = Icons.Rounded.Key,
                label = "AES_IV",
                value = s.ostoraIv,
                onValueChange = { vm.setField(Field.OstoraIv, it) },
                placeholder = "32 hex characters",
                isLast = true,
            )
        }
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
            Text("vplyr 2.1.0", color = t.sub.copy(alpha = 0.7f), fontSize = 11.sp)
        }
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
            .surfPanel(RoundedCornerShape(Dimens.cardRadius), t.surf, t.bd, t.sh, t.rim),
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
    isLast: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    trailing: (@Composable () -> Unit)? = null,
    glyph: String? = null,
) {
    val t = LocalTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Dimens.rowMinHeight)
            .padding(
                start = 14.dp,
                end = 14.dp,
                top = 9.dp,
                bottom = if (isLast) 12.dp else 9.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(22.dp), contentAlignment = Alignment.Center) {
            if (glyph != null) SymbolIcon(glyph, 20.dp, t.sub)
            else Icon(icon, null, tint = t.sub, modifier = Modifier.size(20.dp))
        }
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
            .surfPanel(
                shape = RoundedCornerShape(Dimens.buttonRadius),
                fill = background ?: t.surf,
                border = borderColor ?: t.bd,
                shadow = t.sh,
                rim = t.rim,
                elevation = 14.dp,
            )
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
            .border(1.dp, if (active) t.p1.copy(alpha = 0.32f) else t.bd, RoundedCornerShape(10.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (active) t.p1 else t.tab,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallIconButton(icon: ImageVector, label: String, glyph: String? = null, onClick: () -> Unit) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) t.pill else t.surf)
            .border(1.dp, t.bd, RoundedCornerShape(10.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (glyph != null) SymbolIcon(glyph, 18.dp, if (pressed) t.p1 else t.sub)
        else Icon(icon, label, tint = if (pressed) t.p1 else t.sub, modifier = Modifier.size(18.dp))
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
private fun MenuHost(vm: MainViewModel, s: MainUiState, topOffset: Dp, progress: Float) {
    // Stays composed through the close animation, then goes away entirely.
    if (!s.menuOpen && progress <= 0.001f) return
    MenuOverlay(vm, s, topOffset, progress)
}

@Composable
private fun MenuOverlay(vm: MainViewModel, s: MainUiState, topOffset: Dp, anim: Float) {
    val t = LocalTokens.current
    val density = LocalDensity.current
    var size by remember { mutableStateOf(IntSize.Zero) }
    // The design opens the menu out of the actions pill: origin top right, from
    // scale(74/menuWidth, 40/menuHeight) to 1, .32s on the spring curve, and
    // collapses back the same way in .22s.
    val fromX = if (size.width > 0) with(density) { 74.dp.toPx() } / size.width else 0.42f
    val fromY = if (size.height > 0) with(density) { Dimens.pillHeight.toPx() } / size.height else 0.3f
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = anim }
                .background(t.bgDim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    vm.closeMenu()
                },
        )
        Column(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = topOffset, end = Dimens.gap)
                // the design's menu is content-sized: 146dp wide in the 412
                // viewport, its right edge flush with the actions pill
                .width(IntrinsicSize.Max)
                .widthIn(min = 146.dp)
                .onGloballyPositioned { size = it.size }
                .graphicsLayer {
                    alpha = anim
                    scaleX = fromX + (1f - fromX) * anim
                    scaleY = fromY + (1f - fromY) * anim
                    transformOrigin = TransformOrigin(1f, 0f)
                }
                .surfPanel(RoundedCornerShape(20.dp), t.surf, t.bd, t.sh, t.rim),
        ) {
            MenuItem(
                icon = if (s.day) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                label = if (s.day) "Night Mode" else "Day Mode",
                index = 0,
                open = s.menuOpen,
            ) { vm.toggleDay() }
            Box(Modifier.fillMaxWidth().height(Dimens.gap).background(t.gapBg))
            MenuItem(Icons.Rounded.Settings, "Settings", index = 2, open = s.menuOpen) { vm.openSettings() }
            MenuItem(
                Icons.Rounded.DeleteSweep,
                "Clear History",
                index = 3,
                open = s.menuOpen,
                danger = true,
            ) { vm.askClearHistory() }
        }
    }
}

@Composable
private fun MenuItem(
    icon: ImageVector,
    label: String,
    index: Int = 0,
    open: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val density = LocalDensity.current
    // .menu.entered .mitem: each row fades and lifts in, staggered 30ms apart
    // after a 40ms head start.
    val enter = remember { Animatable(0f) }
    LaunchedEffect(open) {
        if (open) {
            delay(index * 30L + 40L)
            enter.animateTo(1f, tween(200))
        } else {
            enter.snapTo(0f)
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = enter.value
                translationY = (1f - enter.value) * with(density) { (-6).dp.toPx() }
                val k = 0.97f + 0.03f * enter.value
                scaleX = k
                scaleY = k
            }
            .background(if (pressed) t.pill else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (danger) t.err else t.sub, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            color = if (danger) t.err else t.tab,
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
 * The download options sheet: video quality, audio track, subtitles with an off
 * option, then the queue. Rows come from the same prepared stream that builds
 * the DownloadRequest, so what is listed is exactly what gets downloaded.
 */
@Composable
private fun DownloadOptionsSheet(vm: MainViewModel, pending: MainViewModel.PendingDownload) {
    val t = LocalTokens.current
    val options = pending.options
    val selection = pending.selection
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
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Text(
                "Download",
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

            if (pending.episodesLoading) {
                Text(
                    "Reading episodes...",
                    color = t.sub,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else if (pending.episodes.size > 1) {
                OptionSection("Episode") {
                    pending.episodes.take(80).forEachIndexed { index, episode ->
                        OptionRow(
                            label = episode.label,
                            detail = "",
                            selected = pending.episodeIndex == index,
                            onClick = { vm.selectEpisode(index) },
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
            if (pending.resolving) {
                Text(
                    "Resolving the stream...",
                    color = t.sub,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            if (options.video.size > 1) {
                OptionSection("Video") {
                    options.video.forEachIndexed { index, choice ->
                        OptionRow(
                            label = choice.label,
                            detail = choice.detail,
                            selected = selection.video == index,
                            onClick = { vm.selectVideo(index) },
                        )
                    }
                }
            }
            if (options.audio.size > 1) {
                OptionSection("Audio") {
                    options.audio.forEachIndexed { index, choice ->
                        OptionRow(
                            label = choice.label,
                            detail = choice.detail,
                            selected = selection.audio == index,
                            onClick = { vm.selectAudio(index) },
                        )
                    }
                }
            }
            if (options.text.isNotEmpty()) {
                OptionSection("Subtitles") {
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

            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(t.bg)
                        .border(1.dp, t.bd, RoundedCornerShape(10.dp))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            vm.dismissDownloadOptions()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Cancel", color = t.sub, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Box(
                    Modifier
                        .weight(1.4f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(t.pill)
                        .border(1.dp, t.bd, RoundedCornerShape(10.dp))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            vm.confirmPendingDownload()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Download", color = t.p1, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
