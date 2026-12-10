package com.vplyr.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vplyr.player.PlaylistItem
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens
import kotlinx.coroutines.delay

@Composable
fun PlaylistPanel(
    items: List<PlaylistItem>,
    activeIndex: Int,
    visible: Boolean,
    modifier: Modifier = Modifier,
    onItemClick: (Int) -> Unit,
) {
    val listState = rememberLazyListState()
    val density = LocalDensity.current

    // Flexible cards: 24% of screen width clamped to [170dp, 260dp],
    // height derived from the 16:9 cinematic ratio.
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val itemWidth = (screenWidth * PlyrDimens.PlaylistItemWidthFraction)
        .coerceIn(PlyrDimens.PlaylistItemMinWidth, PlyrDimens.PlaylistItemMaxWidth)
    val itemHeight = itemWidth / PlyrDimens.PlaylistItemAspectRatio

    val scale by animateFloatAsState(
        targetValue = if (visible) 1f else 0.98f,
        animationSpec = tween(500),
        label = "playlistScale",
    )
    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(500),
        label = "playlistAlpha",
    )
    val translateY by animateFloatAsState(
        targetValue = if (visible) 0f else with(density) { 20.dp.toPx() },
        animationSpec = tween(500),
        label = "playlistTranslateY",
    )

    LaunchedEffect(visible, activeIndex, items.size) {
        if (visible && activeIndex in items.indices) {
            delay(50)
            val layoutInfo = listState.layoutInfo
            val viewportCenter = layoutInfo.viewportSize.width / 2
            val itemWidthPx = with(density) { itemWidth.toPx().toInt() }
            val scrollOffset = -(viewportCenter - itemWidthPx / 2)
            listState.animateScrollToItem(activeIndex, scrollOffset)
        }
    }

    if (alpha <= 0f && !visible) return

    LazyRow(
        state = listState,
        modifier = modifier
            .scale(scale)
            .graphicsLayer {
                this.alpha = alpha
                translationY = translateY
            },
        horizontalArrangement = Arrangement.spacedBy(PlyrDimens.PlaylistItemGap),
        contentPadding = PaddingValues(horizontal = 0.dp),
        userScrollEnabled = visible,
    ) {
        itemsIndexed(items) { index, item ->
            val isActive = index == activeIndex
            // Playlist items: rgba(255,255,255,0.12) idle, rgba(255,255,255,0.28) active from w.html
            Box(
                modifier = Modifier
                    .width(itemWidth)
                    .height(itemHeight)
                    .scale(if (isActive) 1.02f else 1f)
                    .clip(RoundedCornerShape(PlyrDimens.CornerRadiusPlaylistItem))
                    .background(
                        if (isActive) PlyrColors.PlaylistItemActiveBackground
                        else PlyrColors.PlaylistItemBackground,
                    )
                    .clickable { onItemClick(index) }
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = item.title,
                    color = PlyrColors.TextPrimary,
                    fontSize = PlyrDimens.PlaylistItemFontSize,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = PlyrDimens.PlaylistItemFontSize * 1.4f,
                )
            }
        }
    }
}
