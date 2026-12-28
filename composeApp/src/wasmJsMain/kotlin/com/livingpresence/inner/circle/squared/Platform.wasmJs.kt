package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.Lifecycle
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import kotlin.time.Clock

internal actual fun createHttpClient(): HttpClient = HttpClient(Js)

// Compose's web window is RESUMED only while the page has focus, and STARTED
// otherwise, and mobile Safari gives a page no focus until it is touched. A
// hidden tab keeps its network, so there is nothing to wait for here.
internal actual val onScreenLifecycleState: Lifecycle.State = Lifecycle.State.STARTED

@JsFun("function destroyHls(hls) { if (hls) hls.destroy(); }")
internal external fun destroyHls(hls: kotlin.js.JsAny?)


// onEventClick / loginBackgroundModifier are shared with iOS in nonAndroidMain.

@Composable
internal actual fun PlatformPlayerScreen(
    url: String,
    captionsAvailable: Boolean,
    onClose: () -> Unit,
) {
    // A download's tile has its tagged URL.
    WasmPlayerScreen(RecordingTag.strip(url), captionsAvailable, onClose)
}

@Composable
internal actual fun LiveEventThumbnail(
    event: EventInfo,
    mayCapture: Boolean, // Always: here a download's tile plays the stream, not a file.
    contentDescription: String?,
    modifier: Modifier,
) {
    val eventNumber = event.eventNumber
    val streamUrl = event.streamUrl
    // The grid reuses this tile for whatever the list shows under the same number next.
    val pictureKey = remember(event) { event.pictureKey(Clock.System.now().toEpochMilliseconds()) }
    var still by remember(pictureKey) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(pictureKey) {
        // The cheap 160p sibling where there is one; a feed extra plays its
        // own playlist, muted, as its own preview.
        // Against the host of streamUrl, not the configured default: an
        // account issued no host would otherwise get a hostless URL and no
        // preview at all.
        val url = MediaKitConfig.eventNumberIn(streamUrl)
            ?.let { MediaKitConfig.forStreamUrl(streamUrl)?.renditionUrl(it, RenditionTier.P160) }
            ?: streamUrl
        still = loadGalleryStill(url)
    }

    val picture = still
    if (picture != null) {
        Image(
            bitmap = picture,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
        return
    }
    Box(
        modifier = modifier.background(Brush.linearGradient(listOf(Color(0xFF37474F), Color(0xFF263238)))),
        contentAlignment = Alignment.Center,
    ) {
        // A feed extra's synthetic number would read as nonsense; its title sits
        // right below the tile anyway.
        if (eventNumber < ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE) {
            Text(
                text = "event $eventNumber",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

internal actual val showsAppLinks: Boolean = true
