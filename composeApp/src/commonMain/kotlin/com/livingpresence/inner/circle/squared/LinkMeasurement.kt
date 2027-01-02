package com.livingpresence.inner.circle.squared

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How fast the link is right now, in bits per second: the last segment of the media
 * playlist at [chunklistUrl], timed. 0 if it can't be had, or takes longer than [timeout].
 *
 * For [DropoutQualityRestorer] on the audio-only tier, where the player's own downloads
 * can't tell (#201). They are 12 KB each and spend nearly all their time waiting for the
 * answer. A segment with a picture is big enough for the transfer itself to show. The wait for
 * the answer counts, because the player has to wait as well: with it left out, an overloaded
 * server that answers after seconds looked like a fast link. [timeout] bounds what this takes from the player
 * on a link that turns out to be slow.
 */
internal suspend fun HttpClient.measureLink(chunklistUrl: String, timeout: Duration = 3.seconds): Double = try {
    withTimeoutOrNull(timeout * 2) {
        val segment = get(chunklistUrl).takeIf { it.status.isSuccess() }?.bodyAsText()?.lastSegmentUrl(chunklistUrl)
        if (segment == null) null else withTimeoutOrNull(timeout) { timeDownload(segment) }
    } ?: 0.0
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    0.0
}

private suspend fun HttpClient.timeDownload(url: String): Double {
    val started = TimeSource.Monotonic.markNow()
    return prepareGet(url).execute { response ->
        if (!response.status.isSuccess()) return@execute 0.0
        val body = response.bodyAsChannel()
        val chunk = ByteArray(16 * 1024)
        var bytes = 0L
        while (true) {
            val read = body.readAvailable(chunk)
            if (read < 0) break
            bytes += read
        }
        val seconds = started.elapsedNow().inWholeMicroseconds / 1_000_000.0
        if (bytes == 0L) 0.0 else bytes * 8 / seconds.coerceAtLeast(0.001)
    }
}

/** The last segment in this media playlist, which is at [playlistUrl]. Null if it lists none. */
internal fun String.lastSegmentUrl(playlistUrl: String): String? {
    val reference = lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
    if (reference.startsWith("https://") || reference.startsWith("http://")) return reference
    return playlistUrl.substringBefore('?').substringBeforeLast('/') + "/" + reference
}
