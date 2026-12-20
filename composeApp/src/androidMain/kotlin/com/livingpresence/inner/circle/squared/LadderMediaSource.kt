package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSchemeDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Builds the playback [MediaSource], preferring a synthesized ABR ladder
 * (resolved just-in-time from the event's unadvertised sibling renditions) and
 * falling back to the plain base-URL HLS source if probing fails.
 *
 * The synthesized multivariant playlist is fed via a `data:` URI through
 * [DataSchemeDataSource] → [HlsMediaSource], so `AdaptiveTrackSelection` adapts
 * across 720p/360p/160p/audio-only on the production streams — genuine ABR
 * where the server's own master advertises only one variant.
 */
internal class LadderMediaSourceBuilder(
    private val context: Context,
    private val config: MediaKitConfig = MediaKitConfig.Default,
    /** The download index, keyed by feed ID. Tests hand in their own. */
    private val downloads: () -> Map<Int, DownloadCenter.EventDownloadState> = {
        DownloadCenter.get(context).snapshot()
    },
) {
    /**
     * Resolve (if possible) and build the media source for [eventNumber].
     * Returns the source plus the rendition tiers that made it into the ladder
     * (for the quality menu), or a plain fallback source + null tiers.
     *
     * Use this when the player is owned by the composable (it can set a
     * MediaSource directly).
     */
    suspend fun buildForEvent(
        eventNumber: Int,
        resolver: LadderResolver,
    ): BuildResult = withContext(Dispatchers.IO) {
        val itemResult = resolveForEvent(eventNumber, resolver)
        BuildResult(
            mediaSource = sourceFromUri(itemResult.mediaItemUri),
            renditions = itemResult.renditions,
        )
    }

    /**
     * Resolve the ladder and return a [MediaItem] URI suitable for a
     * service-owned player (a controller can only set a MediaItem, not a
     * MediaSource). The URI is either the synthesized `data:` URI or the plain
     * event URL as a fallback.
     */
    suspend fun resolveForEvent(
        eventNumber: Int,
        resolver: LadderResolver,
        fallbackUrl: String? = null,
    ): ItemResult = withContext(Dispatchers.IO) {
        val ladder = runCatching { resolver.resolve(eventNumber) }.getOrNull()
        if (ladder != null && ladder.renditions.size > 1) {
            ItemResult(
                mediaItemUri = buildDataUri(ladder.masterPlaylistText),
                renditions = ladder.renditions,
            )
        } else {
            // Offline the probe fails, and the URL that was asked for is the
            // stream's master, which isn't in the cache: only the rendition
            // that was downloaded is. Play that one, from the cache.
            val requestedUrl = fallbackUrl ?: config.eventUrl(eventNumber)
            val downloaded = runCatching {
                downloadedRenditionFor(eventNumber, requestedUrl, downloads())
            }.getOrNull()
            val fallbackUri = downloaded ?: requestedUrl

            ItemResult(
                mediaItemUri = fallbackUri,
                renditions = null,
            )
        }
    }

    private fun buildDataUri(playlistText: String): String {
        val base64 = android.util.Base64.encodeToString(
            playlistText.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        return "data:" + MimeTypes.APPLICATION_M3U8 + ";base64," + base64
    }

    private fun sourceFromUri(uri: String): MediaSource {
        // data: scheme → a DataSource.Factory that mints DataSchemeDataSource
        // instances, wrapped so non-data URIs in the playlist still resolve via
        // the default HTTP factory.
        val dataSchemeFactory = DataSource.Factory { DataSchemeDataSource() }
        val factory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(
                DefaultDataSource.Factory(context, dataSchemeFactory),
            )
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        return factory.createMediaSource(mediaItem)
    }

    /** A plain HLS source for [url], used when ladder resolution fails. */
    fun fallbackSource(url: String): MediaSource {
        val factory = DefaultMediaSourceFactory(context)
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        return factory.createMediaSource(mediaItem)
    }

    /** The resolved media source, plus the ladder renditions for the quality menu. */
    internal data class BuildResult(
        val mediaSource: MediaSource,
        /** Non-null only when a multi-rendition ladder was synthesized. */
        val renditions: List<com.livingpresence.mediakit.ProbedRendition>?,
    )

    /** The resolved media-item URI (data: or plain), plus the ladder renditions. */
    internal data class ItemResult(
        val mediaItemUri: String,
        /** Non-null only when a multi-rendition ladder was synthesized. */
        val renditions: List<com.livingpresence.mediakit.ProbedRendition>?,
    )
}

/**
 * The rendition URL a completed download stored for the stream [url] plays, or
 * null when nothing that plays it has been downloaded.
 *
 * Downloads are keyed by feed ID, which is the stream's own number only for a
 * member event. A public concert, or a manifest extra that lists a numbered
 * stream, is downloaded under an ID of its own (from
 * [FeedConfig.CONCERT_EVENT_NUMBER_BASE] for concerts), so looking the stream
 * number up in the index misses it. The stored URL is what was downloaded and
 * is the cache key, so it is matched to [url] by host and stream number, the
 * way iOS finds its downloads ([SavedDownloads.sameStream]), and played as it
 * was stored, at whatever quality was picked. When more than one download holds
 * the stream, the one keyed by [eventNumber] itself comes first.
 */
internal fun downloadedRenditionFor(
    eventNumber: Int,
    url: String,
    downloads: Map<Int, DownloadCenter.EventDownloadState>,
): String? {
    val holders = downloads.values.filter {
        it.state == DownloadCenter.DownloadState.COMPLETED &&
            it.streamUrl.isNotEmpty() &&
            SavedDownloads.sameStream(it.streamUrl, url)
    }
    val holder = holders.firstOrNull { it.eventNumber == eventNumber }
        ?: holders.minByOrNull { it.eventNumber }
    return holder?.streamUrl
}

/** A user-facing label for a rendition tier (used in the quality menu). */
internal fun tierLabel(tier: RenditionTier): String = when (tier) {
    RenditionTier.P720 -> "720p"
    RenditionTier.P360 -> "360p"
    RenditionTier.P160 -> "160p"
    RenditionTier.AUDIO -> "Audio only"
}
