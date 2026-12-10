package com.vplyr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vplyr.theme.PlyrColors

/**
 * Scrollable error overlay: splits the message on "---- debug ----" into a
 * summary (top) and a monospace trace (bottom). Long extraction traces are
 * never silently clipped — the whole column scrolls.
 */
@Composable
fun ErrorOverlay(
    message: String,
    modifier: Modifier = Modifier,
) {
    val parts = message.split("---- debug ----", limit = 2)
    val summary = parts[0].trim()
    val trace = if (parts.size > 1) parts[1].trim() else null
    val clipboard = LocalClipboardManager.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PlyrColors.Background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 24.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { clipboard.setText(AnnotatedString(message)) }) {
                Text(text = "نسخ التقرير", color = PlyrColors.TextPrimary)
            }
        }
        Text(
            text = summary,
            color = PlyrColors.TextPrimary,
        )
        if (!trace.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = trace,
                color = PlyrColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
