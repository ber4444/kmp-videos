package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import io.ktor.client.HttpClient

internal expect fun createHttpClient(): HttpClient

/**
 * The HTTP client engine and offline-download manager are provided via Koin DI,
 * not the platform object.
 */

/**
 * @param captionsAvailable false for a video that never gets live captions (a concert):
 *   no caption menu and no transcription session. See [rememberCaptionController].
 */
@Composable
internal expect fun PlatformPlayerScreen(
    url: String,
    captionsAvailable: Boolean,
    onClose: () -> Unit,
)

/**
 * Platform-specific click handler for event tiles.
 * Wasm bypasses the player screen and opens the stream in a new tab directly.
 */
internal expect fun onEventClick(eventNumber: Int, defaultAction: () -> Unit)

/**
 * Platform-specific thumbnail for a feed tile. Android renders a frame extracted
 * from the stream via a shared [PreviewFrameEngine]; wasmJs copies one from a video
 * that is never on the page.
 *
 * @param event The entry. The frame is pulled from its playlist, or for a numbered
 *   event a cheaper rendition of the same stream, and cached by [pictureKey], not by
 *   the entry's number, which the next concert may get.
 * @param mayCapture False for a tile that stands for a download: only a frame cached
 *   earlier is shown, because by now the address may play another concert.
 * @param contentDescription Accessibility description for the thumbnail.
 * @param modifier Layout modifier from the tile.
 */
@Composable
internal expect fun LiveEventThumbnail(
    event: EventInfo,
    mayCapture: Boolean,
    contentDescription: String?,
    modifier: Modifier,
)

/**
 * The base (720p) playlist URL for [eventNumber]. Delegates to [MediaKitConfig]
 * so the production host lives in one place (the `:mediakit` SDK) rather than
 * being sprinkled through app code.
 */
internal fun getUrl(eventNumber: Int): String =
    MediaKitConfig.Default.eventUrl(eventNumber)

/**
 * Extracts the event number from a stream/rendition [url], or null if none is
 * present — which is the case for the feed's manifest extras, whose URLs are
 * arbitrary and have no rendition ladder behind them.
 *
 * Delegates to [MediaKitConfig.eventNumberIn] so the URL scheme is described in
 * exactly one place.
 */
internal fun parseEventNumber(url: String): Int? = MediaKitConfig.eventNumberIn(url)

/**
 * [streamUrl]'s sibling playlist at [tier], or null when [streamUrl] is not a
 * numbered event or names no host to find the sibling on.
 *
 * Everything before `/live/event` in [streamUrl] is kept, so a stream played
 * through the token service's relay keeps its relay path, and one played from
 * the stream host directly keeps that host. This is how the ABR ladder finds its
 * siblings too (`MediaKitConfig.forStreamUrl`).
 *
 * [MediaKitConfig.Default] is the wrong source, and it was the scrub preview's
 * on both mobile platforms. It holds the host the feed policy last issued, which
 * is none at all for a concert or a review account. Android's engine captured it
 * as the app started, before any host was issued, so on every account it asked
 * ExoPlayer for `/live/event13_160p/playlist.m3u8?DVR`, a path with no scheme or
 * host, and the scrub bubble only ever showed the time. iOS read it fresh at each
 * scrub, which served members and left concerts and review accounts with the
 * same bare path and no frame. So did the web, where that path is one on the web
 * host, which answered 404.
 */
internal fun siblingRenditionUrl(streamUrl: String, tier: RenditionTier): String? {
    val eventNumber = MediaKitConfig.eventNumberIn(streamUrl) ?: return null
    return MediaKitConfig.forStreamUrl(streamUrl)?.renditionUrl(eventNumber, tier)
}

/**
 * Background for the landing screen — the `background_image` photo, cropped to
 * fill.
 *
 * iOS and wasm paint it from the shared `composeResources` copy. Android cannot:
 * the AGP KMP library plugin assembles composeResources for the iOS and wasm
 * targets only, so `Res.drawable.background_image` compiles but throws
 * `MissingResourceException` at runtime. The Android actual reads the host
 * module's `res/drawable` copy instead, via `HostBridge.backgroundDrawableResId`.
 */
@Composable
internal expect fun loginBackgroundModifier(): Modifier

/**
 * The lifecycle state at which the app is on screen and in use, as far as this
 * platform's Compose host reports it. The landing gate waits for it before it
 * spends a stored Discord refresh token (see [RestoreStoredSession]).
 *
 * RESUMED on Android and iOS. STARTED on the web, where Compose's window counts
 * as RESUMED only while the page has focus, and mobile Safari gives a page none
 * until it is touched: a returning member would wait on a spinner for a tap.
 */
internal expect val onScreenLifecycleState: Lifecycle.State

/**
 * Whether the landing page shows [AppLinksRow] (the App Store and Google Play
 * badges and the privacy policy). True on the web only: an installed store build is already
 * where the store links lead, and its store listing carries the policy link.
 */
internal expect val showsAppLinks: Boolean

/**
 * The stores' official badges for [AppLinksRow], from `composeResources/drawable`:
 * `app_store_badge.xml` is Apple's "Download on the App Store" SVG converted path
 * for path, and `google_play_badge.png` is Google's "Get it on Google Play" PNG
 * with only its transparent margin trimmed. iOS and wasm paint those shared
 * copies. Android can't load Compose resources (see [loginBackgroundModifier]) and
 * never shows the row ([showsAppLinks] is false there), so its actuals are blank
 * painters of each badge's size, which keep the row's layout and clicks testable.
 */
@Composable
internal expect fun appStoreBadgePainter(): Painter

/** See [appStoreBadgePainter]. */
@Composable
internal expect fun googlePlayBadgePainter(): Painter
