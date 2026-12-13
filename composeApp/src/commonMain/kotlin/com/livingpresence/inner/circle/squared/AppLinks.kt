package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler

/**
 * Where else the app lives, and the policy Google Play links to. The web build
 * shows these on its landing page; the store builds don't, since someone who
 * installed one is already where these links lead (see [showsAppLinks]).
 */
internal object AppLinks {
    const val GOOGLE_PLAY: String =
        "https://play.google.com/store/apps/details?id=com.livingpresence.inner.circle.squared"
    const val TESTFLIGHT: String = "https://testflight.apple.com/join/YBHu9W7V"
    const val PRIVACY_POLICY: String = "https://ber4444.github.io/kmp-videos/privacy/"
}

/** A row of quiet links under the landing gate: the two stores and the privacy policy. */
@Composable
internal fun AppLinksRow(modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    // Three short labels at bodySmall fit side by side in about 270dp, so a
    // plain Row holds even on a 320dp-wide phone browser.
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppLink("Google Play") { uriHandler.openUri(AppLinks.GOOGLE_PLAY) }
        AppLink("TestFlight") { uriHandler.openUri(AppLinks.TESTFLIGHT) }
        AppLink("Privacy policy") { uriHandler.openUri(AppLinks.PRIVACY_POLICY) }
    }
}

@Composable
private fun AppLink(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.85f),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
