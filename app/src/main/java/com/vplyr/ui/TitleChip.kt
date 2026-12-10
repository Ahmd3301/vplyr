package com.vplyr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens

@Composable
fun TitleChip(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .height(PlyrDimens.TitleHeight)

            .clip(RoundedCornerShape(4.dp))
            .background(PlyrColors.TitleBackground)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = PlyrDimens.TitlePaddingH, vertical = PlyrDimens.TitlePaddingV),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = PlyrColors.TextPrimary,
                fontSize = PlyrDimens.TitleFontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
