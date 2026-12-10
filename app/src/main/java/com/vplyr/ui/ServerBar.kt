package com.vplyr.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vplyr.extractor.ServerOption
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens

/**
 * Top-left "Server's" bar: a fixed toggle chip plus the servers of the current
 * episode. The servers live in a horizontally scrollable row that stops 10dp
 * from the right edge; the toggle stays put while the chips scroll.
 *
 * Tap a chip → play that server for the current episode.
 * Long-press a chip → save it as the per-site default (small dot marks it).
 */
@Composable
fun ServerBar(
    servers: List<ServerOption>,
    selectedServerId: String?,
    defaultServerLabel: String?,
    open: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    onSelect: (ServerOption) -> Unit,
    onSetDefault: (ServerOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (servers.isEmpty()) return
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ServerToggleChip(open = open, enabled = enabled, onClick = onToggle)
        // Collapsed shows ONLY the toggle: the chips appear once the user
        // opens the bar, never before (that was reported as a bug).
        if (open) {
            Spacer(Modifier.width(PlyrDimens.ServerChipGap))
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(PlyrDimens.ServerChipGap),
            ) {
                items(servers, key = { it.id }) { server ->
                    ServerChip(
                        server = server,
                        active = server.id == selectedServerId,
                        isDefault = server.label.equals(defaultServerLabel, ignoreCase = true),
                        enabled = enabled,
                        onClick = { onSelect(server) },
                        onLongClick = { onSetDefault(server) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ServerToggleChip(open: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(PlyrDimens.TitleHeight)
            .clip(RoundedCornerShape(PlyrDimens.CornerRadiusPlaylistItem))
            .background(PlyrColors.ServerToggleBackground)
            .pointerInput(open, enabled) {
                // While the bar is faded out (controls hidden) it must not eat
                // taps meant for the video surface.
                if (enabled) detectTapGestures(onTap = { onClick() })
            },
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = PlyrDimens.TitlePaddingH,
                vertical = PlyrDimens.TitlePaddingV,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Crossfade(
                targetState = open,
                animationSpec = tween(150),
                label = "serverToggleLabel",
            ) { isOpen ->
                Text(
                    text = if (isOpen) "Server's →" else "Server's",
                    color = PlyrColors.TextPrimary,
                    fontSize = PlyrDimens.TitleFontSize,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}

@Composable
private fun ServerChip(
    server: ServerOption,
    active: Boolean,
    isDefault: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .height(PlyrDimens.TitleHeight)
            .clip(RoundedCornerShape(PlyrDimens.CornerRadiusPlaylistItem))
            .background(
                if (active) PlyrColors.ServerChipActiveBackground else PlyrColors.ServerChipBackground,
            )
            .pointerInput(server.id, enabled) {
                if (enabled) {
                    detectTapGestures(onTap = { onClick() }, onLongPress = { onLongClick() })
                }
            }
            .padding(horizontal = PlyrDimens.TitlePaddingH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = server.label,
            color = PlyrColors.TextPrimary,
            fontSize = PlyrDimens.TitleFontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (isDefault) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(PlyrColors.TextPrimary60),
            )
        }
    }
}
