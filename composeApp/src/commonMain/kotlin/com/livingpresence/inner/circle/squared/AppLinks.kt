package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/**
 * Where else the app lives, and the policy Google Play links to. The web build
 * shows these on its landing page; the store builds don't, since someone who
 * installed one is already where these links lead (see [showsAppLinks]).
 */
internal object AppLinks {
    const val GOOGLE_PLAY: String =
        "https://play.google.com/store/apps/details?id=com.livingpresence.inner.circle.squared"
    const val APP_STORE: String = "https://apps.apple.com/us/app/apollo-videos/id6807100352"
    const val PRIVACY_POLICY: String = "https://ber4444.github.io/kmp-videos/privacy/"
}

/**
 * The store badges' height. Apple's minimum on screen is 40 px, and Google
 * Play's badge has to be the same height as the other stores' badges or taller,
 * so both use this one value.
 */
internal val StoreBadgeHeight = 40.dp

/**
 * The clear space both brands require around their badge: a quarter of its
 * height, kept free of text and other graphics, outside the click target.
 */
internal val StoreBadgeClearSpace = StoreBadgeHeight / 4

/**
 * A row of links under the landing gate: Apple's and Google's official store
 * badges, App Store first as Apple asks, then the privacy policy as quiet text.
 * A [FlowRow] lets a 320dp phone browser wrap the badges onto their own lines
 * instead of shrinking them below the brands' minimum size.
 */
@Composable
internal fun AppLinksRow(modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
    ) {
        StoreBadge(
            painter = appStoreBadgePainter(),
            description = "Download on the App Store",
            modifier = Modifier.align(Alignment.CenterVertically),
        ) { uriHandler.openUri(AppLinks.APP_STORE) }
        StoreBadge(
            painter = googlePlayBadgePainter(),
            description = "Get it on Google Play",
            modifier = Modifier.align(Alignment.CenterVertically),
        ) { uriHandler.openUri(AppLinks.GOOGLE_PLAY) }
        AppLink(
            label = "Privacy policy",
            modifier = Modifier.align(Alignment.CenterVertically),
        ) { uriHandler.openUri(AppLinks.PRIVACY_POLICY) }
    }
}

/**
 * One store badge at [StoreBadgeHeight], at the artwork's own aspect ratio, with
 * the required clear space outside the click target. The artwork must not be
 * recoloured, cropped or redrawn. Screen readers announce [description], the
 * badge's own wording.
 */
@Composable
private fun StoreBadge(
    painter: Painter,
    description: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val size = painter.intrinsicSize
    Image(
        painter = painter,
        contentDescription = description,
        contentScale = ContentScale.Fit,
        modifier = modifier
            .padding(StoreBadgeClearSpace)
            .height(StoreBadgeHeight)
            .aspectRatio(size.width / size.height)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Button, onClickLabel = "Open $description", onClick = onClick),
    )
}

@Composable
private fun AppLink(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = modifier) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.85f),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
