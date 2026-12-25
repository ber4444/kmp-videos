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
import com.livingpresence.mediakit.EventInfo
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
    /** The download index. Tests hand in their own. */
    private val downloads: () -> Collection<EventDownloadState> = {
        DownloadCenter.get(context).snapshot().values.map { it.toCommon() }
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
     * MediaSource). The URI is either the synthesized `data:` URI or, as a
     * fallback, what [resolvePlain] makes of the event's URL.
     *
     * @param entry the feed entry [fallbackUrl] belongs to, which says which recording
     *   is wanted. Null for a download picked in the offline gallery, which plays from
     *   disk at once: by now its address may stream another concert.
     */
    suspend fun resolveForEvent(
        eventNumber: Int,
        resolver: LadderResolver,
        fallbackUrl: String? = null,
        entry: EventInfo? = fallbackUrl?.let(PublishedFeed::findByStreamUrl),
    ): ItemResult = withContext(Dispatchers.IO) {
        val requestedUrl = fallbackUrl ?: config.eventUrl(eventNumber)
        if (entry == null) {
            downloadToPlay(requestedUrl, entry)?.let { return@withContext ItemResult(it, renditions = null) }
        }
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
            plainItem(requestedUrl, entry)
        }
    }

    /** What to play for [url], a stream with no ladder: its download, or else the stream. */
    suspend fun resolvePlain(
        url: String,
        entry: EventInfo? = PublishedFeed.findByStreamUrl(url),
    ): ItemResult = withContext(Dispatchers.IO) { plainItem(url, entry) }

    private fun plainItem(url: String, entry: EventInfo?): ItemResult {
        val uri = downloadToPlay(url, entry)
            // The player reads the cache first, by URL, and a download from before URLs
            // were tagged may sit there under this one with an older recording. Any
            // fragment makes it another key, and never leaves the device.
            ?: if (entry != null && savedDownloads().any { it.streamUrl == url }) "$url#stream" else url
        return ItemResult(mediaItemUri = uri, renditions = null)
    }

    private fun downloadToPlay(url: String, entry: EventInfo?): String? =
        savedDownloads().downloadToPlay(url, isListed = entry != null, lengthMs = entry?.recordingMs)?.streamUrl

    private fun savedDownloads(): Collection<EventDownloadState> =
        runCatching { downloads() }.getOrDefault(emptyList())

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

/** A user-facing label for a rendition tier (used in the quality menu). */
internal fun tierLabel(tier: RenditionTier): String = when (tier) {
    RenditionTier.P720 -> "720p"
    RenditionTier.P360 -> "360p"
    RenditionTier.P160 -> "160p"
    RenditionTier.AUDIO -> "Audio only"
}
