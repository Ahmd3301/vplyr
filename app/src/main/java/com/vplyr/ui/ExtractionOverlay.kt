package com.vplyr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vplyr.R
import com.vplyr.theme.PlyrColors

/** Black extraction overlay: sentence + emoji + spinner (Spec §4). */
@Composable
fun ExtractionOverlay(
    message: String = "",
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PlyrColors.Background),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "\u23F3",
                fontSize = 40.sp,
                color = PlyrColors.TextPrimary,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = message.ifBlank { stringResource(R.string.extraction_loading) },
                color = PlyrColors.TextPrimary,
                fontSize = 15.sp,
            )
            Spacer(modifier = Modifier.height(16.dp))
            LoadingSpinner()
        }
    }
}
