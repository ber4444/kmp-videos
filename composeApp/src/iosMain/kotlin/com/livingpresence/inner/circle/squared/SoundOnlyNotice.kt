package com.livingpresence.inner.circle.squared

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Says why there is sound but no moving picture: the connection is too slow for
 * the lowest video tier, so AVPlayer is on the ladder's audio-only one (see
 * [iosLadderPlaylist]). Without it, a concert opened on such a link looks broken,
 * with nothing but an empty frame.
 *
 * iOS only. ExoPlayer never plays that tier from a ladder that also lists video.
 */
@Composable
internal fun SoundOnlyNotice(visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible = visible, modifier = modifier, enter = fadeIn(), exit = fadeOut()) {
        Text(
            text = "Slow connection, sound only",
            color = Color.White,
            modifier = Modifier
                .semantics { liveRegion = LiveRegionMode.Polite }
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.7f))
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
