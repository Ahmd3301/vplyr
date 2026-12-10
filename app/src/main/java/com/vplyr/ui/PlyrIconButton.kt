package com.vplyr.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.vplyr.theme.PlyrColors
import com.vplyr.theme.PlyrDimens
import androidx.compose.ui.draw.rotate

@Composable
fun PlyrIconButton(
    icon: Painter,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    rotationDegrees: Float = 0f,
    selected: Boolean = false,
    onActivate: () -> Unit = {},
) {
    var pressed by remember { mutableStateOf(false) }
    val active = pressed || selected || expanded
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = tween(300),
        label = "buttonScale",
    )
    val backgroundColor by animateColorAsState(
        targetValue = if (active) PlyrColors.ButtonActiveBackground else PlyrColors.ButtonIdleBackground,
        animationSpec = tween(if (active) 80 else 180),
        label = "buttonBackground",
    )

    Box(
        modifier = modifier
            .size(PlyrDimens.ButtonSize)
            .scale(scale)
            .clip(RoundedCornerShape(PlyrDimens.ButtonCornerRadius))
            .background(backgroundColor)
            .semantics { this.contentDescription = contentDescription }
            .pointerInput(onClick) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        tryAwaitRelease()
                        pressed = false
                    },
                    onTap = {
                        onActivate()
                        onClick()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = icon,
            contentDescription = null,
            modifier = Modifier
                .size(PlyrDimens.ButtonIconSize)
                .rotate(rotationDegrees),
            tint = PlyrColors.TextPrimary,
        )
    }
}
