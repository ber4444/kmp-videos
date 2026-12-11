package com.livingpresence.inner.circle.squared

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * A single shared, muted, video-only ExoPlayer used to extract poster frames
 * from the `_160p` rendition for feed tiles and scrub-preview frames for the
 * player seekbar.
 *
 * One decoder instead of N per-tile players is the legitimate version of "frame
 * recycling" — MediaCodec owns the decoded-frame buffers; we own one extractor
 * and a two-tier poster cache (memory LRU → disk store). Cost per unique
 * thumbnail ≈ one 2 s segment at ~262 kbps ≈ 65 KB of network, decode trivial
 * at 284×160. The disk tier means a decoded poster survives process death and
 * is not re-decoded on relaunch (plan.md FU-2).
 *
 * Scrub-preview frames use a separate in-memory LRU keyed by event number +
 * position (rounded to the nearest keyframe — [KEYFRAME_GRANULARITY_MS] — so
 * repeated scrubs over the same ~2 s span are free, per plan.md Scrutiny #1).
 * The disk tier is intentionally poster-only (scrub frames are ephemeral).
 *
 * Frames are captured by rendering onto an off-screen [android.media.ImageReader]
 * surface and copying the resulting [Bitmap].
 *
 * Lookup order: memory LRU → disk → network decode. On a miss after decode, the
 * frame is written to both tiers. The disk store is bounded ([DISK_CACHE_BYTES])
 * with oldest-file LRU eviction; all disk I/O runs on [Dispatchers.IO].
 */
internal class PreviewFrameEngine(
    private val context: Context,
) {
    private val bitmapCache: LruCache<Int, Bitmap> = object : LruCache<Int, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    /** Scrub-preview frames: keyed by event number + keyframe bucket (plan.md FU-1). */
    private val scrubCache: LruCache<Long, Bitmap> = object : LruCache<Long, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }

    /**
     * The two-tier disk store. File-based, keyed by event number; bounded by
     * [DISK_CACHE_BYTES] with oldest-last-modified LRU eviction. Guarded by
     * [diskMutex] so concurrent reads/writes/evictions stay consistent.
     */
    private val diskCache = DiskFrameCache(
        dir = File(context.cacheDir, DISK_CACHE_DIR),
        maxBytes = DISK_CACHE_BYTES,
    )

    /** Cached frame for an event, or null while loading / on failure. */
    fun cachedBitmap(eventNumber: Int): Bitmap? = bitmapCache.get(eventNumber)

    /**
     * Extract a poster frame for the feed entry [eventNumber]: load the smallest
     * available rendition of [streamUrl], seek ~10% in (CLOSEST_SYNC), grab a
     * frame. Returns null on any failure (the tile then shows a placeholder, per
     * "no placeholder for a failed 404" → but a *late* thumbnail failure is a
     * soft degrade, not a list removal).
     *
     * For a numbered event the cheap `_160p` rendition is tried first, falling
     * back to `_360p` and then the base one; a feed extra has no siblings, so
     * its own playlist is the only candidate.
     *
     * Lookup order is memory LRU → disk → network decode; on a decode the frame
     * is written back to both tiers. [eventNumber] is the cache key throughout,
     * which is why extras get synthetic numbers rather than sharing one.
     */
    suspend fun requestFrame(
        eventNumber: Int,
        streamUrl: String,
        width: Int,
        height: Int,
    ): Bitmap? {
        // Tier 1: memory.
        bitmapCache.get(eventNumber)?.let { return it }

        // Tier 2: disk. A disk hit is promoted into memory so the next read is free.
        val fromDisk = diskCache.read(eventNumber, width, height)
        if (fromDisk != null) {
            bitmapCache.put(eventNumber, fromDisk)
            return fromDisk
        }

        // Tier 3: network decode.
        for (url in frameCandidates(streamUrl)) {
            val frame = captureFrame(
                url = url,
                width = width,
                height = height,
                positionMs = null,
            )
            if (frame != null) {
                bitmapCache.put(eventNumber, frame)
                diskCache.write(eventNumber, frame)
                return frame
            }
        }
        return null
    }

    /**
     * Cheapest-first rendition URLs to try for a poster frame of [streamUrl].
     *
     * Sized against the host of [streamUrl] rather than [config]. The configured
     * default is empty for an account that was issued no host — every review
     * account — and the candidates were then hostless and unresolvable, producing
     * no frame and a grey placeholder where the poster should be. Falling back to
     * the URL itself means the worst case is a full-size grab, not none.
     */
    private fun frameCandidates(streamUrl: String): List<String> =
        listOf(RenditionTier.P160, RenditionTier.P360, RenditionTier.P720)
            .mapNotNull { tier -> siblingRenditionUrl(streamUrl, tier) }
            .ifEmpty { listOf(streamUrl) }

    /** Cached scrub-preview frame for [eventNumber] at [positionMs], or null. */
    fun cachedScrubBitmap(eventNumber: Int, positionMs: Long): Bitmap? =
        scrubCache.get(scrubCacheKey(eventNumber, positionMs))

    /**
     * Extract a scrub-preview frame at [positionMs] on the `_160p` sibling of
     * [streamUrl], the playlist the player is playing. The position is snapped to
     * the nearest ~2 s keyframe (`SeekParameters.CLOSEST_SYNC`) and the cache key
     * is bucketed to match, so repeated scrubs over the same span reuse one frame
     * (plan.md Scrutiny #1 + FU-1). Cost per unique stop ≈ 65 KB.
     *
     * [eventNumber] keys the cache; [streamUrl] says where the frames come from.
     */
    suspend fun requestScrubFrame(
        eventNumber: Int,
        streamUrl: String,
        positionMs: Long,
        width: Int,
        height: Int,
    ): Bitmap? {
        val cacheKey = scrubCacheKey(eventNumber, positionMs)
        scrubCache.get(cacheKey)?.let { return it }

        // Only `_160p` here, unlike the poster path's fallback chain: a scrub is
        // interactive, and trying three renditions in series would spend longer
        // failing than the user spends on the whole drag. If `_160p` is missing
        // the bubble falls back to its time-only form, and so it does when
        // [streamUrl] names no host to find `_160p` on.
        val url = siblingRenditionUrl(streamUrl, RenditionTier.P160) ?: return null
        val frame = captureScrubFrame(
            url = url,
            width = width,
            height = height,
            positionMs = bucketPosition(positionMs),
        )
        if (frame != null) {
            scrubCache.put(cacheKey, frame)
        }
        return frame
    }

    /** Snaps [positionMs] to the nearest keyframe boundary ([KEYFRAME_GRANULARITY_MS]). */
    private fun bucketPosition(positionMs: Long): Long {
        val granularity = KEYFRAME_GRANULARITY_MS
        return (positionMs / granularity) * granularity
    }

    /** Packs event number + bucketed position into one cache key. */
    private fun scrubCacheKey(eventNumber: Int, positionMs: Long): Long {
        val bucket = bucketPosition(positionMs)
        return (eventNumber.toLong() shl EVENT_SHIFT) or (bucket and POSITION_MASK)
    }

    /**
     * A prepared extraction player kept alive across scrub requests.
     *
     * Building and preparing an [ExoPlayer] costs seconds — long enough that the
     * per-request player the scrub path used to create never finished before the
     * next drag position cancelled it, so a scrub preview frame effectively never
     * appeared. Held open for the duration of a drag, only the seek remains.
     */
    private class ScrubSession(
        val url: String,
        val width: Int,
        val height: Int,
        val player: ExoPlayer,
        val reader: ImageReaderCapture,
    ) {
        /**
         * Set when the renderer puts a frame on the surface. Cleared before each
         * seek so a capture can tell "the frame for the position I just asked
         * for" from "whatever was already sitting there".
         *
         * Without this the reuse optimisation actively lies: `seekTo` returns
         * immediately, the surface still holds the previous frame, and PixelCopy
         * happily succeeds on it — so every preview showed a stale position
         * instead of the one under the finger.
         */
        val frameRendered = java.util.concurrent.atomic.AtomicBoolean(false)

        private val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                frameRendered.set(true)
            }
        }

        init {
            player.addListener(listener)
        }

        fun release() {
            runCatching { player.removeListener(listener) }
            runCatching { player.release() }
            runCatching { reader.release() }
        }
    }

    private var scrubSession: ScrubSession? = null

    /** Serializes access to [scrubSession] — drags can overlap requests. */
    private val scrubSessionMutex = Mutex()

    /**
     * Releases the reusable scrub player. Called when a drag ends, so an idle
     * decoder is not left holding a surface and a network buffer.
     */
    fun endScrub() {
        scrubSession?.release()
        scrubSession = null
    }

    /**
     * Extracts a scrub frame using the reusable [ScrubSession], creating one on
     * first use (or when the URL/size changes) and seeking on every use after.
     */
    private suspend fun captureScrubFrame(
        url: String,
        width: Int,
        height: Int,
        positionMs: Long,
    ): Bitmap? = scrubSessionMutex.withLock {
        val existing = scrubSession
        val session = if (existing != null &&
            existing.url == url &&
            existing.width == width &&
            existing.height == height
        ) {
            existing
        } else {
            existing?.release()
            val reader = ImageReaderCapture(width.coerceAtLeast(2), height.coerceAtLeast(2))
            // Left running on purpose. Pausing it looks tidier — one seeked frame
            // at a time, no drift — but the capture surface is a SurfaceTexture
            // nothing ever consumes from, so a paused player queues a frame and
            // stops, and PixelCopy goes back to finding nothing to read. That is
            // the same "no previously queued frames" failure the feed thumbnails
            // had. A running player keeps frames flowing, and the render signal
            // below is what keeps the captured one honest.
            val player = buildExtractionPlayer(url, reader, startPlaying = true)
            ScrubSession(url, width, height, player, reader).also { scrubSession = it }
        }

        val frame = withTimeoutOrNull(EXTRACT_TIMEOUT_MS) {
            // Bounded: a paused extraction player does not reliably advertise
            // STATE_READY, so waiting for it indefinitely parks the capture until
            // the drag ends and cancels it — the reason previews stopped
            // appearing entirely. seekTo is valid in any state; ExoPlayer queues
            // it. So give READY a chance, then seek regardless.
            val readyDeadline = android.os.SystemClock.uptimeMillis() + READY_WAIT_MS
            while (session.player.playbackState != Player.STATE_READY &&
                android.os.SystemClock.uptimeMillis() < readyDeadline
            ) {
                if (session.player.playbackState == Player.STATE_ENDED) return@withTimeoutOrNull null
                delay(SEEK_POLL_MS)
            }
            // Arm the flag *before* seeking, then wait for the renderer to report
            // a frame for the new position. Capturing straight after seekTo reads
            // back whatever the previous seek left on the surface.
            session.frameRendered.set(false)
            session.player.seekTo(positionMs)

            // Bounded, not unbounded. Waiting forever for onRenderedFirstFrame
            // means that if the renderer does not report one — which it may not,
            // depending on how the seek resolves against what is already
            // buffered — the whole capture burns the outer timeout and returns
            // nothing, so no preview appears at all. Past this deadline the
            // seeked frame is on the surface regardless; capturing it is far
            // better than giving up.
            val renderDeadline = android.os.SystemClock.uptimeMillis() + RENDER_WAIT_MS
            while (!session.frameRendered.get() &&
                android.os.SystemClock.uptimeMillis() < renderDeadline
            ) {
                if (session.player.playbackState == Player.STATE_ENDED) return@withTimeoutOrNull null
                delay(SEEK_POLL_MS)
            }
            // settleMs = 0: the render signal above already told us a frame for
            // this position is up, so any extra delay only lets a running player
            // drift further past it.
            session.reader.awaitFrame(settleMs = 0L)
        }
        frame?.let { cropToAspectRatio(it, width, height) }
    }

    /**
     * A muted, video-only, lowest-bitrate player rendering into [reader].
     *
     * @param startPlaying the poster path lets it run to reach a first frame;
     *   the scrub path keeps it paused and drives it purely by seeking.
     */
    private fun buildExtractionPlayer(
        url: String,
        reader: ImageReaderCapture,
        startPlaying: Boolean = true,
    ): ExoPlayer =
        ExoPlayer.Builder(context)
            .setTrackSelector(
                androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
                    // Video-only, lowest bitrate available.
                    parameters = buildUponParameters()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .setForceLowestBitrate(true)
                        .build()
                },
            )
            .build()
            .apply {
                setVideoSurface(reader.surface)
                volume = 0f
                // CLOSEST_SYNC gives keyframe-accurate seeking (~2 s here); for
                // the poster path (10%) the difference is invisible at tile size.
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
                setMediaItem(
                    MediaItem.Builder()
                        .setUri(url)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build(),
                )
                prepare()
                playWhenReady = startPlaying
            }

    private suspend fun captureFrame(
        url: String,
        width: Int,
        height: Int,
        positionMs: Long?,
    ): Bitmap? {
        val reader = ImageReaderCapture(width.coerceAtLeast(2), height.coerceAtLeast(2))
        val player = buildExtractionPlayer(url, reader)

        return try {
            val frame: Bitmap? = withTimeoutOrNull(EXTRACT_TIMEOUT_MS) {
                if (positionMs == null) {
                    // Poster path: wait until the player knows the duration, then
                    // seek ~10% in.
                    while (player.duration == C.TIME_UNSET || player.duration <= 0L) {
                        if (player.playbackState == Player.STATE_ENDED ||
                            player.playbackState == Player.STATE_IDLE
                        ) return@withTimeoutOrNull null
                        delay(SEEK_POLL_MS)
                    }
                    player.seekTo((player.duration * SEEK_FRACTION).toLong())
                } else {
                    // Scrub path: wait until prepared, then seek to the requested
                    // position (snapped to the nearest sync point above).
                    while (player.playbackState == Player.STATE_IDLE ||
                        player.playbackState == Player.STATE_BUFFERING
                    ) {
                        if (player.playbackState == Player.STATE_ENDED) return@withTimeoutOrNull null
                        delay(SEEK_POLL_MS)
                    }
                    player.seekTo(positionMs)
                }
                // Wait for the seek to land a rendered frame.
                reader.awaitFrame()
            }
            // Recenter-crop to the requested aspect ratio (tiles are 16:9).
            frame?.let { cropToAspectRatio(it, width, height) }
        } catch (_: Throwable) {
            null
        } finally {
            player.release()
            reader.release()
        }
    }

    /**
     * Shrinks the *memory* footprint by evicting the least-recently-used frames.
     * Memory pressure is intentionally not a reason to drop the persistent disk
     * cache (it exists precisely so frames survive) — so this touches memory
     * only. The disk store is bounded and prunes itself on write.
     */
    fun trimToCount(keep: Int) {
        // LruCache evicts by access order automatically; this is a hook for
        // onTrimMemory(MODERATE) in Phase 4 to shrink proactively.
        if (bitmapCache.size() > keep) {
            bitmapCache.trimToSize(keep)
        }
        // Scrub frames are ephemeral and bulkier under active scrubbing — trim them
        // more aggressively (keep half) since they're cheap to re-extract.
        scrubCache.trimToSize(keep / 2)
    }

    /**
     * Releases all tiers. The memory LRU + scrub caches are cleared immediately;
     * the disk store is purged asynchronously (fire-and-forget — purge does not
     * block tile rendering, and [release] is called from a composable disposal
     * where blocking would be wrong).
     */
    fun release() {
        bitmapCache.evictAll()
        scrubCache.evictAll()
        endScrub()
        diskCache.purge()
    }

    private fun cropToAspectRatio(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val targetAr = targetW.toFloat() / targetH.toFloat()
        val srcAr = src.width.toFloat() / src.height.toFloat()
        if (kotlin.math.abs(srcAr - targetAr) < 0.01f) return src
        val (newW, newH) = if (srcAr > targetAr) {
            val h = src.height; val w = (h * targetAr).toInt(); w to h
        } else {
            val w = src.width; val h = (w / targetAr).toInt(); w to h
        }
        val x = (src.width - newW) / 2
        val y = (src.height - newH) / 2
        return Bitmap.createBitmap(src, x, y, newW, newH)
    }

    companion object {
        /** ~12 MB of bitmaps (≈ 75 frames at 284×160 ARGB). */
        private const val CACHE_BYTES = 12 * 1024 * 1024
        private const val SEEK_FRACTION = 0.10
        private const val SEEK_POLL_MS = 50L
        private const val EXTRACT_TIMEOUT_MS = 8_000L

        /**
         * How long a scrub capture waits for the renderer to confirm a frame for
         * the seeked position before capturing anyway. Long enough for a normal
         * seek to land, short enough to stay interactive.
         */
        private const val RENDER_WAIT_MS = 1_200L

        /**
         * How long to give the extraction player to reach STATE_READY before
         * seeking anyway. A paused player may never report it.
         */
        private const val READY_WAIT_MS = 2_000L

        /** Disk cache directory under [Context.getCacheDir] (system-managed, purged on low space). */
        private const val DISK_CACHE_DIR = "media_thumbnails"

        /** Disk cache cap: ~50 MB ≈ hundreds of JPEG thumbnails. */
        private const val DISK_CACHE_BYTES = 50L * 1024 * 1024

        /** Scrub-preview keyframe granularity: positions bucket to ~2 s (this server's GOP). */
        internal const val KEYFRAME_GRANULARITY_MS = 2_000L
        private const val EVENT_SHIFT = 40
        private const val POSITION_MASK = (1L shl EVENT_SHIFT) - 1L
    }
}

/**
 * [streamUrl]'s sibling playlist at [tier], or null when [streamUrl] is not a
 * numbered event or names no host to find the sibling on.
 *
 * Everything before `/live/event` in [streamUrl] is kept, so a stream played
 * through the token service's relay keeps its relay path, and one played from
 * the stream host directly keeps that host. This is how the ABR ladder finds its
 * siblings too (`MediaKitConfig.forStreamUrl`).
 *
 * [MediaKitConfig.Default] is the wrong source, and was the scrub preview's.
 * It holds the host the feed policy last issued, which is none at all for a
 * concert or a review account, and none yet when the engine is created as the
 * app starts. The preview engine captured it then, so on every account it asked
 * ExoPlayer for `/live/event13_160p/playlist.m3u8?DVR`, a path with no scheme or
 * host. That failed with a `FileNotFoundException`, and the scrub bubble only
 * ever showed the time.
 */
internal fun siblingRenditionUrl(streamUrl: String, tier: RenditionTier): String? {
    val eventNumber = MediaKitConfig.eventNumberIn(streamUrl) ?: return null
    return MediaKitConfig.forStreamUrl(streamUrl)?.renditionUrl(eventNumber, tier)
}

/**
 * The disk tier of [PreviewFrameEngine]'s frame cache: a bounded, file-based
 * store keyed by event number, surviving process death so frames aren't
 * re-decoded on relaunch (plan.md FU-2).
 *
 * - Format: JPEG quality 85 (thumbnails are ARGB_8888 284×160 — small, JPEG is
 *   fine and ~6× smaller than PNG). Files are named `frame_{eventNumber}.jpg`.
 * - Eviction: oldest by `lastModified` when the store exceeds [maxBytes]. A
 *   read touches `lastModified`, so reads count as LRU access.
 * - Thread-safety: every read/write/eviction runs under [diskMutex] on
 *   [Dispatchers.IO]; [purge] spawns a worker thread (fire-and-forget).
 */
private class DiskFrameCache(
    private val dir: File,
    private val maxBytes: Long,
) {
    init {
        dir.mkdirs()
    }

    private val diskMutex = Mutex()

    /**
     * Decodes the cached JPEG for [eventNumber], or null on miss/decode error.
     *
     * Downsampled to [reqWidth]×[reqHeight] rather than decoded at full size.
     * Today's files are written at the requested size already, so `inSampleSize`
     * normally lands on 1 — but the cache is keyed on the event number alone, so
     * a file written for a larger request (or by an older build, or after the
     * capture size changes) would otherwise be decoded at whatever resolution it
     * happens to hold. The bounds pass costs no pixel memory.
     */
    suspend fun read(eventNumber: Int, reqWidth: Int, reqHeight: Int): Bitmap? = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            val file = fileFor(eventNumber)
            if (!file.exists()) return@withLock null
            runCatching {
                val path = file.absolutePath
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
                }
                BitmapFactory.decodeFile(path, options)?.also {
                    // Touch lastModified so reads count as LRU access.
                    file.setLastModified(System.currentTimeMillis())
                }
            }.getOrNull()
        }
    }

    /**
     * Largest power-of-two subsample that still covers [reqWidth]×[reqHeight].
     * Returns 1 when the bounds pass failed (`outWidth` is -1 on a corrupt file)
     * or the source is already no larger than requested.
     */
    private fun sampleSizeFor(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        var sample = 1
        while (srcWidth / (sample * 2) >= reqWidth && srcHeight / (sample * 2) >= reqHeight) {
            sample *= 2
        }
        return sample
    }

    /** Compresses [bitmap] to JPEG and writes it, then prunes to [maxBytes]. */
    suspend fun write(eventNumber: Int, bitmap: Bitmap) = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            val file = fileFor(eventNumber)
            runCatching {
                file.outputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                }
            }
            prune()
        }
    }

    /** Deletes the whole store (called from [PreviewFrameEngine.release]). */
    fun purge() {
        // Fire-and-forget on a worker thread; release() is invoked from
        // composable disposal where blocking the caller would be wrong, and any
        // leftover cache files are harmless (self-purging under [maxBytes] on
        // the next write).
        Thread { dir.listFiles()?.forEach { it.delete() } }.start()
    }

    private fun fileFor(eventNumber: Int): File = File(dir, "frame_$eventNumber.jpg")

    /** Drops oldest files (by lastModified) until total size ≤ [maxBytes]. */
    private fun prune() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            total -= file.length()
            file.delete()
        }
    }

    private companion object {
        const val JPEG_QUALITY = 85
    }
}

/**
 * CompositionLocal providing the shared [PreviewFrameEngine]. Created once per
 * app session and released on disposal.
 */
internal val LocalPreviewFrameEngine = staticCompositionLocalOf<PreviewFrameEngine?> { null }

@Composable
internal fun rememberPreviewFrameEngine(): PreviewFrameEngine {
    val context = LocalContext.current
    val engine = remember { PreviewFrameEngine(context) }
    DisposableEffect(engine) {
        onDispose { engine.release() }
    }
    return engine
}

/**
 * Composable that loads and displays a poster frame for the feed entry
 * [eventNumber] using the shared [PreviewFrameEngine], with an in-memory LRU
 * cache. The Android actual of [LiveEventThumbnail].
 */
@Composable
internal actual fun LiveEventThumbnail(
    eventNumber: Int,
    streamUrl: String,
    contentDescription: String?,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val engine = LocalPreviewFrameEngine.current ?: remember { PreviewFrameEngine(context) }
    var bitmap by remember(eventNumber) { mutableStateOf<Bitmap?>(engine.cachedBitmap(eventNumber)) }

    LaunchedEffect(eventNumber, streamUrl) {
        if (bitmap == null) {
            // Tile render size — small, since _160p is 284×160 already.
            bitmap = engine.requestFrame(eventNumber, streamUrl, width = 284, height = 160)
        }
    }

    val bmp = bitmap
    if (bmp != null) {
        androidx.compose.foundation.Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            filterQuality = FilterQuality.Low,
        )
    } else {
        ThumbnailPlaceholder(eventNumber = eventNumber, modifier = modifier)
    }
}

@Composable
private fun ThumbnailPlaceholder(eventNumber: Int, modifier: Modifier) {
    androidx.compose.foundation.layout.Box(
        modifier = modifier.background(
            androidx.compose.ui.graphics.Brush.linearGradient(
                listOf(Color(0xFF37474F), Color(0xFF263238)),
            ),
        ),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        // Only a numbered event has a number worth showing; a feed extra's
        // synthetic one would read as nonsense, and its title is right below.
        if (eventNumber < ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE) {
            androidx.compose.material3.Text(
                text = "event $eventNumber",
                color = androidx.compose.ui.graphics.Color.White,
                style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
            )
        }
    }
}
