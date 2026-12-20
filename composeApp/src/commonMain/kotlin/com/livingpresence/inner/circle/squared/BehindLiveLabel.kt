package com.livingpresence.inner.circle.squared

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Tells a viewer of a live event over the picture that they are behind live, and takes
 * them there with one tap, while the player's controls are hidden. [BehindLive] decides
 * when; while the controls are up, their own Jump to live button says the same.
 *
 * The caller passes null for [secondsBehind] wherever the label must not be: while the
 * controls are up, in Picture in Picture, and over an error. It fades out with the words
 * it had, as [SlowConnectionNotice] does.
 *
 * It sits at the bottom centre, clear of the iOS home indicator. Captions sit there too
 * while [captionsShown], so then it goes to the top centre, clear of the status bar and
 * the Dynamic Island. Android hides its system bars in the player, so there the insets
 * come down to the display cutout.
 */
@Composable
internal fun BoxScope.BehindLiveLabel(
    secondsBehind: Double?,
    captionsShown: Boolean,
    onJumpToLive: () -> Unit,
) {
    // Not snapshot state: only the words to fade out with, read when the label recomposes.
    val lastShown = remember { DoubleArray(1) }
    if (secondsBehind != null) lastShown[0] = secondsBehind
    val side = if (captionsShown) WindowInsetsSides.Top else WindowInsetsSides.Bottom
    AnimatedVisibility(
        visible = secondsBehind != null,
        modifier = Modifier
            .align(if (captionsShown) Alignment.TopCenter else Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(side + WindowInsetsSides.Horizontal))
            .padding(horizontal = 24.dp, vertical = CAPTION_EDGE_INSET_DP.dp),
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        Button(
            onClick = onJumpToLive,
            colors = ButtonDefaults.buttonColors(
                containerColor = Color.Black.copy(alpha = 0.7f),
                contentColor = Color.White,
            ),
            // In portrait the label sits on the black bar under the video, where a dark pill
            // alone vanished and the words read as a caption rather than a button.
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.6f)),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        ) {
            JumpToLiveText(secondsBehind ?: lastShown[0])
        }
    }
}

/**
 * The words on a Jump to live button: how far behind live the viewer is, or plain "Jump to
 * live" while [secondsBehind] is null. Screen readers get [behindLiveSpokenLabel] instead
 * of the short form, whose "s" and "·" read badly.
 */
@Composable
internal fun JumpToLiveText(secondsBehind: Double?) {
    if (secondsBehind == null) {
        Text("Jump to live")
        return
    }
    val spoken = behindLiveSpokenLabel(secondsBehind)
    Text(
        text = behindLiveText(secondsBehind),
        textAlign = TextAlign.Center,
        modifier = Modifier.clearAndSetSemantics { contentDescription = spoken },
    )
}
