package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.PlaylistInspector
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** An answer to a request for a playlist. No [status] means none came. */
internal class PlaylistReply(val status: HttpStatusCode?, val text: String = "")

/**
 * Asks whether a stream is worth loading again, for [GiveUpRecovery].
 *
 * For a recording, whether the server serves it. A live event takes more. An overloaded or
 * restarted server may answer with a playlist that has stopped growing, or say for a while
 * that the event isn't there at all. Loading the first would play its last seconds over and
 * over, and giving up on the second would lose an event that is back a minute later. So:
 * - A live playlist has to have moved on within [standsStillAfter]. It grows by a segment of
 *   a few seconds at a time, so an unchanged one means nothing before that.
 * - Whatever goes wrong counts as passing, for as long as [patience]. After that the event
 *   is most likely over: a finished one often leaves its playlist as it was, without an end.
 *
 * @param isLive whether the player, or the feed, took the stream for a live one. A playlist
 *   that answers tells by itself.
 */
internal class LivePulse(
    private val url: String,
    private val isLive: () -> Boolean,
    private val clock: () -> Long,
    private val patience: Duration = 10.minutes,
    private val standsStillAfter: Duration = 9.seconds,
    private val fetch: suspend (url: String) -> PlaylistReply,
) {
    private var lastEdge: Long? = null
    private var lastMovedMs = 0L
    private var wasLive = false
    private var troubleSinceMs: Long? = null
    private var mustMove = false
    private var stuckAtEdge: Long? = null

    /**
     * The player has failed because the playlist stopped growing, so it is no use before it has
     * grown. Without this the first answers were taken for a live event that goes on, and Android
     * played the same last seconds three times over.
     */
    fun stoodStill() {
        mustMove = true
        stuckAtEdge = null
    }

    suspend fun ask(): StreamAnswer {
        val answer = answerFor(lookUp())
        if (answer == StreamAnswer.SERVED) {
            troubleSinceMs = null
            return answer
        }
        if (answer == StreamAnswer.NONE || answer == StreamAnswer.REFUSED) return answer
        val now = clock()
        val since = troubleSinceMs ?: now.also { troubleSinceMs = it }
        return if (now - since >= patience.inWholeMilliseconds) StreamAnswer.REFUSED else answer
    }

    /** The media playlist, by way of the one that lists it. */
    private suspend fun lookUp(): PlaylistReply {
        val reply = fetch(url)
        if (reply.status?.isSuccess() != true || MEDIA_PLAYLIST_TAG in reply.text) return reply
        val media = PlaylistInspector.parseMaster(reply.text).firstOrNull { !it.isIFrameOnly && it.uri.isNotBlank() }
            ?: return reply
        return fetch(resolved(media.uri))
    }

    private fun answerFor(reply: PlaylistReply): StreamAnswer {
        val status = reply.status ?: return StreamAnswer.NONE
        if (!status.isSuccess()) {
            val passes = status in TRY_LATER || status.value >= 500 || wasLive || isLive()
            return if (passes) StreamAnswer.BUSY else StreamAnswer.REFUSED
        }
        val edge = liveEdgeOf(reply.text) ?: return StreamAnswer.SERVED
        wasLive = true
        if (edge != lastEdge) lastMovedMs = clock()
        lastEdge = edge
        if (mustMove) {
            val stuckAt = stuckAtEdge ?: edge.also { stuckAtEdge = it }
            if (edge == stuckAt) return StreamAnswer.STANDS_STILL
            mustMove = false
        }
        val standsStill = clock() - lastMovedMs >= standsStillAfter.inWholeMilliseconds
        return if (standsStill) StreamAnswer.STANDS_STILL else StreamAnswer.SERVED
    }

    private fun resolved(reference: String): String =
        if ("://" in reference) reference else url.substringBefore('?').substringBeforeLast('/') + "/" + reference

    private companion object {
        const val MEDIA_PLAYLIST_TAG = "#EXTINF"
        val TRY_LATER = setOf(HttpStatusCode.RequestTimeout, HttpStatusCode.TooManyRequests)
    }
}

/**
 * How many segments a live playlist has had since the event began, or null if the playlist
 * isn't a live one. The number, not the last segment's name: that has a session token in it.
 */
internal fun liveEdgeOf(playlist: String): Long? {
    if ("#EXT-X-ENDLIST" in playlist || "#EXTINF" !in playlist) return null
    var first = 0L
    var segments = 0L
    for (line in playlist.lineSequence()) {
        if (line.startsWith("#EXTINF")) segments++
        if (line.startsWith(MEDIA_SEQUENCE)) first = line.removePrefix(MEDIA_SEQUENCE).trim().toLongOrNull() ?: 0
    }
    return first + segments
}

private const val MEDIA_SEQUENCE = "#EXT-X-MEDIA-SEQUENCE:"

/** Asks for a playlist. A server under load may take many seconds, hence the long [timeout]. */
internal suspend fun HttpClient.askForPlaylist(url: String, timeout: Duration = 12.seconds): PlaylistReply = try {
    withTimeoutOrNull(timeout) {
        prepareGet(url).execute { PlaylistReply(it.status, if (it.status.isSuccess()) it.bodyAsText() else "") }
    } ?: PlaylistReply(null)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    PlaylistReply(null)
}
