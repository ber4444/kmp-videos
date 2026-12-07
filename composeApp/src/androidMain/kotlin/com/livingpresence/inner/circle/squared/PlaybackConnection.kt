package com.livingpresence.inner.circle.squared

import android.content.ComponentName
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.livingpresence.mediakit.MediaKitConfig

/**
 * Connects to [PlaybackService] and exposes its [MediaController] (which
 * implements [Player], so it can drive a surface). The controller is shared for
 * the composition's lifetime; released on disposal.
 *
 * Returns null until the connection resolves; the caller shows a loading state
 * in the meantime.
 */
@Composable
internal fun rememberPlaybackController(context: Context): MediaController? {
    var controller by remember { mutableStateOf<MediaController?>(null) }

    DisposableEffect(context) {
        val sessionToken = SessionToken(
            context,
            ComponentName(context, PlaybackService::class.java),
        )
        val future = MediaController.Builder(context, sessionToken).buildAsync()
        future.addListener(
            Runnable {
                runCatching { future.get() }.onSuccess { controller = it }
            },
            MoreExecutors.directExecutor(),
        )
        onDispose {
            runCatching {
                future.cancel(true)
                controller?.release()
            }
            controller = null
        }
    }

    return controller
}

/** The app's name as the session shows it: the artist line, and the car's browse root. */
internal const val APP_DISPLAY_NAME: String = "Apollo Videos"

/**
 * Session and browse artwork until events carry thumbnails of their own: a raster image
 * in `:androidApp`'s `res/drawable-nodpi`.
 *
 * It has to be a plain image file in every configuration. Media3 loads it through
 * `RawResourceDataSource`, which opens the file with `Resources.openRawResourceFd` and
 * decodes the bytes as a bitmap. Android Auto loads the browse-row icons from the same URI.
 * `mipmap/ic_launcher`, the URI used before, resolves to the adaptive-icon XML on API 26+.
 * The APK stores that file compressed, so it can't be opened as a file descriptor, and
 * the notification and the session got no artwork. `drawable-nodpi` gives one file with
 * no density variants or scaling.
 *
 * Only this string names the resource, so `res/raw/keep.xml` keeps it from the
 * resource shrinker.
 */
internal val APP_ARTWORK_URI: android.net.Uri =
    android.net.Uri.parse("android.resource://com.livingpresence.inner.circle.squared/drawable/app_artwork")

/**
 * Builds the [MediaItem] the player screen hands to the service-owned player, for the
 * feed entry it was opened with ([sourceUrl]), playing [uri].
 *
 * Title and media ID come from the feed entry, never from [uri]. A synthesized ladder
 * is a `data:` URI with no event number in it, so deriving the title from it named every
 * laddered stream "Apollo Videos", which is what the notification and the car's media
 * card showed. The media ID is what lets a car resume the same entry later.
 */
internal fun playbackMediaItem(uri: String, sourceUrl: String): MediaItem {
    val entry = PublishedFeed.findByStreamUrl(sourceUrl)
    return playbackMediaItem(
        uri = uri,
        title = entry?.title ?: titleFor(sourceUrl),
        mediaId = entry?.let { CarMediaIds.forEvent(it.eventNumber) },
    )
}

/**
 * Builds a playable HLS [MediaItem] with session metadata (title, artist, artwork).
 *
 * The production streams are HLS, so the mime type is forced to
 * [MimeTypes.APPLICATION_M3U8] (a `data:` URI carrying the synthesized
 * multivariant playlist isn't obviously HLS from its scheme). For arbitrary
 * demo sources (e.g. a plain `.mp4`), use [demoMediaItem] instead — forcing
 * HLS on an MP4 breaks playback.
 */
internal fun playbackMediaItem(uri: String, title: String, mediaId: String? = null): MediaItem =
    mediaItem(uri, MimeTypes.APPLICATION_M3U8, title, mediaId)

/**
 * Builds a [MediaItem] for an arbitrary demo source (plan.md FU-4). The mime
 * type is *not* forced by default (ExoPlayer infers it from the URL/extension),
 * which is correct for `.mp4` clips and for HLS masters whose `.m3u8` path is
 * self-describing. Pass [mimeType] only when the type can't be inferred.
 */
internal fun demoMediaItem(url: String, title: String, mimeType: String? = null): MediaItem =
    mediaItem(url, mimeType, title, mediaId = null)

private fun mediaItem(url: String, mimeType: String?, title: String, mediaId: String?): MediaItem {
    val builder = MediaItem.Builder()
        .setUri(url)
        .setMediaMetadata(
            androidx.media3.common.MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(APP_DISPLAY_NAME)
                .setArtworkUri(APP_ARTWORK_URI)
                .build(),
        )
    if (mediaId != null) builder.setMediaId(mediaId)
    if (mimeType != null) builder.setMimeType(mimeType)
    return builder.build()
}

private fun titleFor(url: String): String {
    val eventNumber = parseEventNumber(url)
    return if (eventNumber != null) "Event $eventNumber" else APP_DISPLAY_NAME
}
