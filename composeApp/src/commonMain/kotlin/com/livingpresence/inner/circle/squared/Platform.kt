package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import com.livingpresence.mediakit.MediaKitConfig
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
 * from the stream via a shared [PreviewFrameEngine]; wasmJs shows a poster
 * placeholder with a hover-to-play overlay.
 *
 * @param eventNumber Identity of the entry — the cache key for the extracted
 *   frame, not necessarily a number the URL can be derived from (manifest extras
 *   are numbered synthetically).
 * @param streamUrl The playlist to pull the frame from. For a numbered event the
 *   platform may substitute a cheaper rendition of the same stream.
 * @param contentDescription Accessibility description for the thumbnail.
 * @param modifier Layout modifier from the tile.
 */
@Composable
internal expect fun LiveEventThumbnail(
    eventNumber: Int,
    streamUrl: String,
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
