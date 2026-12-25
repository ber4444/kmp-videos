package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

/**
 * Per-event download state surfaced to the UI (common shape across platforms).
 *
 * [streamUrl] is the URL that was actually enqueued — a specific rendition of a
 * numbered event, or a manifest extra's own playlist, tagged with the recording it
 * is ([RecordingTag]). The offline fallback in `GalleryScreen` needs it: when the
 * feed cannot be loaded, this is the only record of where a downloaded extra came
 * from. Empty when the platform cannot report it.
 *
 * [title] is the feed's title for the entry when it was enqueued, so the offline
 * fallback can show a concert's name rather than one guessed from its URL. Empty
 * when the platform did not record one.
 *
 * [measuredMs] is how long the media of a finished download is, for one from before
 * the tag. 0 when it isn't known.
 */
internal data class EventDownloadState(
    val eventNumber: Int,
    val state: DownloadStatus,
    val percent: Float,
    val streamUrl: String = "",
    val title: String = "",
    val measuredMs: Long = 0L,
)

/**
 * Per-event download lifecycle.
 *
 * [WAITING] is distinct from [QUEUED]: the download is accepted but cannot make
 * progress until a platform requirement is met (no network, or Wi-Fi-only is on
 * and the device is metered). Showing it as `0%` is indistinguishable from a
 * stalled transfer, so the UI calls it out.
 */
internal enum class DownloadStatus { QUEUED, WAITING, DOWNLOADING, COMPLETED, FAILED, REMOVING, NOT_DOWNLOADED }

/** User-selectable download quality. ~220 MB/h at 360p vs ~450 MB/h at 720p. */
internal enum class DownloadQuality { P720, P360, P160, AUDIO }

/** Maps a user-facing [DownloadQuality] to the mediakit [RenditionTier]. */
internal fun DownloadQuality.toRenditionTier(): RenditionTier = when (this) {
    DownloadQuality.P720 -> RenditionTier.P720
    DownloadQuality.P360 -> RenditionTier.P360
    DownloadQuality.P160 -> RenditionTier.P160
    DownloadQuality.AUDIO -> RenditionTier.AUDIO
}

/**
 * Platform abstraction over offline downloads. Android backs this with the
 * `DownloadCenter` (DownloadService + WorkManager + SimpleCache); wasmJs is a
 * no-op (web has no offline-download path in this phase).
 *
 * Only bounded (non-live) events are downloadable — [EventInfo.isLive] gates
 * the download affordance in the UI. Feed extras are downloadable too, at
 * whatever single rendition their playlist offers: [DownloadQuality] applies
 * only to entries with the ladder ([EventInfo.hasRenditionLadder]).
 */
internal interface DownloadController {
    /** True if the platform supports background downloading of VOD events. */
    val isSupported: Boolean

    /**
     * Every download by its own number, kept current. That is the event number it was
     * downloaded under, which may be another entry's by now: see [downloadOf].
     */
    val states: StateFlow<Map<Int, EventDownloadState>>

    /** Enqueue a download for [event] at [tier] (default 360p for size). No-op for live events. */
    fun enqueue(event: EventInfo, tier: DownloadQuality = DownloadQuality.P360)

    /** Remove the download with the number [eventNumber] in [states]. */
    fun remove(eventNumber: Int)

    /** Refresh the state snapshot from the underlying download manager. */
    fun refresh()
}

/**
 * Removes each download as soon as a newer video is known to be at its address
 * ([replacedBy]), for as long as it is collected. The new one is not downloaded in its place:
 * its tile offers that, and it is the viewer's data to spend.
 *
 * @param feed What the feeds were last seen to hold: [PublishedFeed.lastLoaded].
 * @param playing The URL in the player, or null. A download is left alone while its address
 *   is playing. With its files gone the player would go on from the network, where the
 *   new video's segments may have the same names.
 */
internal suspend fun DownloadController.removeReplaced(feed: Flow<List<EventInfo>>, playing: Flow<String?>) {
    combine(feed, states, playing) { events, downloads, url ->
        downloads.values.replacedBy(events)
            .filterNot { url != null && SavedDownloads.sameStream(it.streamUrl, url) }
            .map { it.eventNumber }
    }.collect { it.forEach(::remove) }
}

/** Platform download-controller factory. Android wires the DownloadCenter; wasmJs is a no-op. */
@Composable
internal expect fun rememberDownloadController(): DownloadController

/** Resolve a download from the stream URL, independently of its feed/cache ID. */
internal fun EventInfo.downloadUrl(tier: RenditionTier): String {
    val streamNumber = MediaKitConfig.eventNumberIn(streamUrl) ?: return streamUrl
    val streamConfig = MediaKitConfig.forStreamUrl(streamUrl) ?: return streamUrl
    return streamConfig.renditionUrl(streamNumber, tier)
}

/**
 * The downloads a viewer of [feedSource]'s feed may see: the members' downloads in the
 * member feed, and the concerts' in the public concerts, never the two mixed.
 *
 * Downloads outlive sign-out, so without this a failed public manifest would reveal a
 * member's downloads as its offline fallback. The gallery and Android Auto's Downloads
 * folder both list through it, so the car never shows what the phone would not.
 */
internal fun Map<Int, EventDownloadState>.visibleIn(feedSource: FeedSource): Map<Int, EventDownloadState> =
    filterKeys { number ->
        (number >= FeedConfig.CONCERT_EVENT_NUMBER_BASE) == (feedSource == FeedSource.CONCERTS)
    }

/**
 * Completed downloads as gallery tiles, for when the feed cannot be loaded.
 *
 * What was downloaded is a specific rendition URL, and for a manifest entry it
 * is the only way back to the stream: the feed that named it is exactly what
 * failed to load. Only a real event number (below
 * [ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE]) can rebuild a missing URL. A
 * manifest extra or public concert with no recorded URL is left out, because
 * rebuilding from its synthetic ID would play a stream that does not exist.
 */
internal fun Collection<EventDownloadState>.toOfflineEvents(): List<EventInfo> =
    filter { it.state == DownloadStatus.COMPLETED }
        .mapNotNull { state ->
            val url = state.streamUrl.ifEmpty {
                if (state.eventNumber < ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE) {
                    MediaKitConfig.Default.eventUrl(state.eventNumber)
                } else {
                    return@mapNotNull null
                }
            }
            EventInfo(
                eventNumber = state.eventNumber,
                isLive = false,
                durationMs = state.recordingMs,
                title = state.title.ifEmpty {
                    MediaKitConfig.eventNumberIn(url)
                        ?.let { "Event $it" }
                        ?: ExtraVideoCatalog.titleFromUrl(url)
                },
                streamUrl = url,
            )
        }
