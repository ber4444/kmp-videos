package com.livingpresence.inner.circle.squared

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Says why the picture isn't moving on a slow or lost link. Without it, a concert on such
 * a link looks broken, with nothing but an empty or frozen frame.
 *
 * On iOS (see [SlowLinkMonitor]), either AVPlayer is on the ladder's audio-only tier and
 * only sound plays, or it has stalled and is waiting for data, or it has given up on the
 * stream (see [GiveUpRecovery]).
 *
 * On Android, ExoPlayer has stalled in the same way, or it is waiting for a lost connection
 * (`LostLinkPolicy`), or the link is too slow for a picture and the app has swapped the ladder
 * for its sound (`SoundOnlyFallback`).
 */
@Composable
internal fun SlowConnectionNotice(notice: SlowLinkNotice, modifier: Modifier = Modifier) {
    // Cross-fades between the messages, and keeps the words on screen while
    // the notice fades out.
    AnimatedContent(
        targetState = notice,
        modifier = modifier,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
    ) { shown ->
        val text = shown.text ?: return@AnimatedContent
        Text(
            text = text,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.7f))
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
