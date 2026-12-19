package com.livingpresence.inner.circle.squared

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Shows that playback is waiting for data, both when a video opens and when it
 * freezes partway through on a slow connection.
 *
 * It sits on a dark disc because the empty picture area is white on iOS, where a
 * bare white spinner can't be seen. The delay keeps it from flashing on the short
 * waits that a seek causes on a good connection.
 */
@Composable
internal fun BufferingSpinner(visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(delayMillis = 300)),
        exit = fadeOut(),
    ) {
        CircularProgressIndicator(
            color = Color.White,
            modifier = Modifier
                .semantics { contentDescription = "Loading" }
                .background(Color.Black.copy(alpha = 0.7f), CircleShape)
                .padding(12.dp),
        )
    }
}
