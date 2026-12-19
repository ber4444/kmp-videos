package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import com.livingpresence.inner.circle.squared.generated.resources.Res
import com.livingpresence.inner.circle.squared.generated.resources.app_store_badge
import com.livingpresence.inner.circle.squared.generated.resources.background_image
import com.livingpresence.inner.circle.squared.generated.resources.google_play_badge
import org.jetbrains.compose.resources.painterResource

/**
 * Actuals shared by every non-Android target (iOS + web). Both open events via the
 * default in-app action and paint the same login background, so these live in the
 * `nonAndroidMain` source set rather than being duplicated per platform.
 */
internal actual fun onEventClick(eventNumber: Int, defaultAction: () -> Unit) {
    defaultAction()
}

@Composable
internal actual fun loginBackgroundModifier(): Modifier = Modifier.paint(
    painter = painterResource(Res.drawable.background_image),
    contentScale = ContentScale.Crop,
)

@Composable
internal actual fun appStoreBadgePainter(): Painter = painterResource(Res.drawable.app_store_badge)

@Composable
internal actual fun googlePlayBadgePainter(): Painter = painterResource(Res.drawable.google_play_badge)
