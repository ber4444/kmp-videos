package com.livingpresence.inner.circle.squared

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import cnames.supported.AVPlayerBridge
import com.livingpresence.mediakit.RenditionTier
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorTimedOut
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.writeToURL
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Extracts gallery and scrub-preview frames through AVPlayer.
 *
 * AVAssetImageGenerator supports HLS only for I-frame-only playlists. Our
 * ordinary media playlists do not provide one, so feeding the generator either
 * the playlist or a hand-picked segment reliably produces no image. AVPlayer
 * owns HLS loading and decoding, and the native bridge returns its first
 * decoded frame at the requested position.
 */
@OptIn(ExperimentalForeignApi::class)
internal class PreviewFrameEngine {

    private val cacheDir: NSURL by lazy {
        val urls = NSFileManager.defaultManager.URLsForDirectory(NSCachesDirectory, NSUserDomainMask)
        val caches = urls.first() as NSURL
        val dir = caches.URLByAppendingPathComponent("ics-cache")!!
        NSFileManager.defaultManager.createDirectoryAtURL(
            url = dir,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        dir
    }

    /**
     * A frame of [streamUrl] at [timeMs], from its cheapest sibling rendition.
     *
     * [streamUrl] has no default on purpose. It used to default to
     * `MediaKitConfig.Default.eventUrl(eventNumber)`, and the scrub preview took
     * that default: for a concert or a review account, which are issued no host,
     * it was a bare `/live/eventN/playlist.m3u8?DVR` path and no frame ever
     * appeared. [pictureKey] names the frame in the disk cache, which never expires:
     * see the function of that name.
     *
     * [patience] says how long a capture may take; see [FramePatience]. Without
     * [mayDownload], only a frame saved earlier is returned. [onTimeout] is called if the
     * frame didn't come in time, as opposed to a stream that can't be played.
     */
    suspend fun getFrame(
        pictureKey: String,
        timeMs: Long,
        streamUrl: String,
        patience: FramePatience = FramePatience.SCRUB_PREVIEW,
        mayDownload: Boolean = true,
        onTimeout: () -> Unit = {},
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        val fileUrl = cacheDir.URLByAppendingPathComponent("${pictureKey}_$timeMs.jpg")!!

        if (NSFileManager.defaultManager.fileExistsAtPath(fileUrl.path!!)) {
            NSData.dataWithContentsOfURL(fileUrl)?.toImageBitmap()?.let { return@withContext it }
        }

        if (!mayDownload) return@withContext null

        val capture = suspend {
            firstCapturedFrame(frameCandidates(streamUrl)) { url ->
                captureFrame(url, timeMs, patience.timeout).also { if (it == FrameCapture.TimedOut) onTimeout() }
            }
        }
        val queue = patience.queue
        val image = (if (queue != null) queue.withPermit { capture() } else capture())
            ?: return@withContext null
        val data = UIImageJPEGRepresentation(image, 0.7) ?: return@withContext null
        data.writeToURL(fileUrl, atomically = true)
        data.toImageBitmap()
    }

    /**
     * Mirrors Android: try the cheapest rendition but do not require it, see
     * [firstCapturedFrame].
     *
     * Sized against the host of [streamUrl] rather than the configured default
     * ([siblingRenditionUrl]). The default is empty for an account issued no
     * host — every review account — and the candidates were then hostless,
     * unresolvable, and silently produced no frame at all: a grey placeholder
     * where the poster should be. Falling back to the URL itself means the worst
     * case is a full-size frame grab, not none.
     */
    private fun frameCandidates(streamUrl: String): List<String> =
        listOf(RenditionTier.P160, RenditionTier.P360, RenditionTier.P720)
            .mapNotNull { tier -> siblingRenditionUrl(streamUrl, tier) }
            .ifEmpty { listOf(streamUrl) }

    private suspend fun captureFrame(url: String, timeMs: Long, timeout: Duration): FrameCapture<UIImage> =
        suspendCancellableCoroutine { continuation ->
            val nsUrl = NSURL.URLWithString(url)
            if (nsUrl == null) {
                continuation.resume(FrameCapture.Unplayable)
                return@suspendCancellableCoroutine
            }
            val stop = AVPlayerBridge.capturePreviewFrameForURL(
                url = nsUrl,
                atTime = CMTimeMakeWithSeconds(timeMs / 1000.0, 600),
                timeout = timeout.inWholeMilliseconds / 1000.0,
            ) { image, error ->
                if (continuation.isActive) {
                    if (image == null) {
                        println("PreviewFrameEngine: $url failed — ${error?.localizedDescription}")
                    }
                    continuation.resume(
                        when {
                            image != null -> FrameCapture.Captured(image)
                            error?.domain == NSURLErrorDomain && error?.code == NSURLErrorTimedOut ->
                                FrameCapture.TimedOut
                            else -> FrameCapture.Unplayable
                        },
                    )
                }
            }
            // The tile leaves the screen as its concert opens, and a scrub moves on
            // to the next position. Either way the player needs the link now.
            continuation.invokeOnCancellation { stop?.invoke() }
        }
}

/**
 * How long a frame capture may take, and whether it waits its turn.
 *
 * A scrub preview is worthless a few seconds late, so it keeps the short limit. A
 * gallery thumbnail is worth the wait: at 500 kbps the 160p one needs about 170 KB,
 * some 2.7 s of download alone, and with the 3 s limit it never loaded and so was
 * never cached either (#185). Opening a concert still cancels the capture (#178),
 * so the longer wait costs the player nothing. Thumbnails share the link, so only a
 * few download at once, or on a slow link every tile would run out of time together.
 */
internal enum class FramePatience(val timeout: Duration, val queue: Semaphore?) {
    SCRUB_PREVIEW(3.seconds, null),
    GALLERY_THUMBNAIL(20.seconds, Semaphore(permits = 3)),
}

/** What came of reading a frame from one rendition. */
internal sealed interface FrameCapture<out T : Any> {
    data class Captured<T : Any>(val frame: T) : FrameCapture<T>

    /** The rendition can't be played, for example because the server doesn't have it. */
    data object Unplayable : FrameCapture<Nothing>

    /** No frame came in time: the link is slow, or the server is. */
    data object TimedOut : FrameCapture<Nothing>
}

/**
 * The first frame [capture] gets out of [urls], which run from the cheapest
 * rendition to the heaviest.
 *
 * A rendition that can't be played hands over to the next one. A timeout ends the
 * search: the next rendition is heavier, so on a link too slow for this one it
 * would only download more and fail as well (#176).
 */
internal suspend fun <T : Any> firstCapturedFrame(
    urls: List<String>,
    capture: suspend (url: String) -> FrameCapture<T>,
): T? {
    for (url in urls) {
        when (val result = capture(url)) {
            is FrameCapture.Captured -> return result.frame
            FrameCapture.Unplayable -> continue
            FrameCapture.TimedOut -> return null
        }
    }
    return null
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toImageBitmap(): ImageBitmap? {
    val size = length.toInt()
    if (size == 0) return null
    val bytes = ByteArray(size)
    bytes.usePinned { pinned ->
        memcpy(pinned.addressOf(0), this.bytes, length)
    }
    return runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
}
