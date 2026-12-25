package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import kotlinx.browser.window
import kotlinx.browser.document
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import org.w3c.dom.HTMLVideoElement
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import androidx.compose.ui.ExperimentalComposeUiApi
import kotlin.time.Clock

internal actual fun createHttpClient(): HttpClient = HttpClient(Js)

// Compose's web window is RESUMED only while the page has focus, and STARTED
// otherwise, and mobile Safari gives a page no focus until it is touched. A
// hidden tab keeps its network, so there is nothing to wait for here.
internal actual val onScreenLifecycleState: Lifecycle.State = Lifecycle.State.STARTED

/**
 * Shows the frame at 1 s of the stream at [url] in [videoElement], and loads no more than
 * that takes.
 *
 * hls.js goes on filling the buffer of a paused video, by default until it holds 10 minutes:
 * 300 segments and 22 MB of 160p for one still. `maxMaxBufferLength`, in seconds, ends that.
 * It doesn't keep a live stream's playlist from being loaded again every few seconds, so
 * once the frame is there, loading stops altogether.
 */
@JsFun("""
function attachHls(videoElement, url) {
    if (window.Hls && window.Hls.isSupported()) {
        var hls = new window.Hls({ maxMaxBufferLength: 1 });
        hls.loadSource(url);
        hls.attachMedia(videoElement);
        hls.on(window.Hls.Events.MANIFEST_PARSED, function() {
            videoElement.currentTime = 1;
        });
        videoElement.addEventListener('loadeddata', function() {
            hls.stopLoad();
        }, { once: true });
        return hls;
    } else if (videoElement.canPlayType('application/vnd.apple.mpegurl')) {
        videoElement.src = url;
        videoElement.play().catch(function(){});
    }
    return null;
}
""")
internal external fun attachHls(videoElement: HTMLVideoElement, url: String): kotlin.js.JsAny?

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

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal actual fun LiveEventThumbnail(
    event: EventInfo,
    mayCapture: Boolean, // Always: here a download's tile plays the stream, not a file.
    contentDescription: String?,
    modifier: Modifier,
) {
    val eventNumber = event.eventNumber
    val streamUrl = event.streamUrl
    var bounds by remember { mutableStateOf<Rect?>(null) }
    // The grid reuses this tile for whatever the list shows under the same number next.
    val pictureKey = remember(event) { event.pictureKey(Clock.System.now().toEpochMilliseconds()) }
    val video = remember(pictureKey) { document.createElement("video") as HTMLVideoElement }

    Box(
        modifier = modifier
            .background(Brush.linearGradient(listOf(Color(0xFF37474F), Color(0xFF263238))))
            .onGloballyPositioned { coordinates -> bounds = coordinates.boundsInWindow() },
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

    // The video lies over the canvas, so it has to follow the tile. Only its place changes:
    // made anew for every step of a scroll, it loaded its frame again each time.
    // Compose measures in device pixels and CSS doesn't: undivided, the still came out
    // three times too big on an iPhone and covered most of the page.
    val currentBounds = bounds ?: return
    val density = LocalDensity.current.density
    SideEffect {
        video.style.apply {
            setProperty("left", "${currentBounds.left / density}px")
            setProperty("top", "${currentBounds.top / density}px")
            setProperty("width", "${currentBounds.width / density}px")
            setProperty("height", "${currentBounds.height / density}px")
        }
    }

    DisposableEffect(video) {
        video.style.apply {
            setProperty("position", "absolute")
            setProperty("z-index", "100")
            setProperty("pointer-events", "none")
            setProperty("object-fit", "cover")
        }
        video.muted = true

        document.body?.appendChild(video)
        // The cheap 160p sibling where there is one; a feed extra plays its
        // own playlist, muted, as its own preview.
        // Against the host of streamUrl, not the configured default: an
        // account issued no host would otherwise get a hostless URL and no
        // preview at all.
        val url = MediaKitConfig.eventNumberIn(streamUrl)
            ?.let { MediaKitConfig.forStreamUrl(streamUrl)?.renditionUrl(it, RenditionTier.P160) }
            ?: streamUrl
        val hls = attachHls(video, url)

        onDispose {
            destroyHls(hls)
            video.remove()
        }
    }
}

internal actual val showsAppLinks: Boolean = true
