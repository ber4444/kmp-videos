package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What came back when [GiveUpRecovery] asked whether the stream is there again. */
internal enum class StreamAnswer {
    /** The server served the playlist, so the connection is back. */
    SERVED,

    /** The server answered, but won't serve this stream, so loading it again can't help. */
    REFUSED,

    /** No answer, or one that says to try later. */
    NONE,
}

/** What [GiveUpRecovery] is doing about a stream that AVPlayer gave up on. */
internal enum class RecoveryState {
    /** Nothing: the player is getting data, or the viewer has paused it. */
    IDLE,

    /** Waiting for the stream to answer, or for the reloaded stream to play. */
    RECONNECTING,

    /** Out of things to try. Only the viewer pressing Play starts it again. */
    STOPPED,
}

/** The parts of the iOS player that [GiveUpRecovery] needs. */
internal interface GiveUpPlayer {
    /** AVPlayer has abandoned the item and says so. Only loading it again can help. */
    fun hasGivenUp(): Boolean

    /** The requested rate is above zero. AVPlayer sets it to zero itself when it gives up. */
    fun wantsToPlay(): Boolean

    /** The picture and sound are moving. */
    fun isPlaying(): Boolean

    /** It has an item and should be playing, but waits for data. */
    fun isStalled(): Boolean

    /** Changes whenever the item takes in data. */
    fun loadProgress(): Double

    /**
     * Loads the same stream again and plays on from the same position. Cancelling this
     * before it returns leaves the player as it was.
     */
    suspend fun reloadAndPlay()
}

/**
 * Gets the iOS player going again after a dropout that AVPlayer doesn't survive.
 *
 * AVPlayer rides out short dropouts itself. After a longer one, of some 20 seconds
 * or more, it can end up in either of two dead ends, where it never asks for data
 * again although the connection is back:
 *
 * - It gives up: it plays out its buffer, reports that the item failed to play to
 *   its end, and pauses itself.
 * - It goes silent: it keeps waiting, and reports nothing. Seen less often.
 *
 * Neither play nor a seek gets it out of them, only loading the stream again. So this
 * asks the server for the stream's playlist until it gets an answer, and then reloads.
 * It asks first because a reload replaces the last picture with an empty frame, and
 * fails at once while the connection is still down.
 *
 * A player that has gone silent looks like one on a very slow link. It counts as silent
 * only after [silentAfterMs] without any data ([loadingAfterMs] if the item hasn't
 * played yet, because playlists count as no data). Once the server answers, the player
 * gets [graceMs] to carry on by itself, as it usually does.
 *
 * All this is only for a viewer who is watching: [viewerPaused] calls it off, and a
 * paused player stays paused. After [maxReloads] reloads in a row that didn't hold for
 * [settledAfterMs], it stops too, so a stream that is broken rather than unreachable
 * doesn't reload for ever. Play starts it afresh.
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target. Not thread
 * safe: call it from the main thread, as the player screen does.
 */
internal class GiveUpRecovery(
    private val player: GiveUpPlayer,
    private val askForStream: suspend () -> StreamAnswer,
    private val retryDelays: List<Duration> = listOf(1.seconds, 2.seconds, 4.seconds),
    private val maxReloads: Int = 5,
    private val settledAfterMs: Long = 10_000,
    private val silentAfterMs: Long = 10_000,
    private val loadingAfterMs: Long = 40_000,
    private val graceMs: Long = 10_000,
) {
    /**
     * [RecoveryState.RECONNECTING] from the moment the player is found stuck until it
     * plays again, the viewer pauses, or there is nothing more to try. The screen shows
     * playback as waiting meanwhile, although a player that gave up calls itself paused.
     */
    var state: RecoveryState by mutableStateOf(RecoveryState.IDLE)
        private set

    private var viewerWatches = false
    private var wantedToPlay = false
    private var playPressedOutside = false
    private var itemHasPlayed = false
    private var reloads = 0
    private var playingSinceMs: Long? = null
    private var silentSinceMs: Long? = null
    private var lastProgress = 0.0
    private var attempt: Job? = null

    /** The viewer pressed Pause, which also calls off a recovery that is under way. */
    fun viewerPaused() {
        viewerWatches = false
        playPressedOutside = false
        stop()
    }

    /** The viewer pressed Play, so an earlier run of failed reloads no longer counts. */
    fun viewerPlayed() {
        viewerWatches = true
        playPressedOutside = false
        reloads = 0
        if (state == RecoveryState.STOPPED) state = RecoveryState.IDLE
    }

    /**
     * The viewer is back in the app, which iOS may have suspended in the middle of a wait.
     * Drops that wait, so that the next [check] asks for the stream at once.
     */
    fun viewerReturned() {
        attempt?.cancel()
        attempt = null
    }

    /** Looks at the player, and starts or ends a recovery in [scope]. Call it several times a second. */
    fun check(nowMs: Long, scope: CoroutineScope) {
        val wantsToPlay = player.wantsToPlay()
        val playPressed = wantsToPlay && !wantedToPlay
        wantedToPlay = wantsToPlay
        if (player.hasGivenUp()) {
            playingSinceMs = null
            silentSinceMs = null
            itemHasPlayed = false
            // The system's own play buttons, such as the one in the Picture in Picture
            // window, start AVPlayer directly. That gets nothing out of an item it has
            // given up on, so it counts as Play on this screen. AVPlayer leaves the rate
            // up after that, so when it drops again, the viewer has pressed Pause there.
            if (playPressed) {
                viewerPlayed()
                playPressedOutside = true
            } else if (playPressedOutside && !wantsToPlay) {
                viewerPaused()
            }
            if (viewerWatches) start(scope)
            return
        }

        playPressedOutside = false

        // AVPlayer reports giving up before it drops the rate to zero, so a zero here
        // is a real pause, from this screen, Picture in Picture or a phone call.
        viewerWatches = wantsToPlay
        val playing = player.isPlaying()
        if (playing) itemHasPlayed = true
        followPlayback(nowMs, playing)

        val silent = silentFor(nowMs) >= if (itemHasPlayed) silentAfterMs else loadingAfterMs
        when {
            !viewerWatches || playing || state == RecoveryState.STOPPED -> stop()
            silent -> if (reloads < maxReloads) start(scope)
            // Data is coming in again. A reloaded item is still reconnecting until it plays.
            itemHasPlayed -> stop()
        }
    }

    private fun followPlayback(nowMs: Long, playing: Boolean) {
        val since = if (playing) playingSinceMs ?: nowMs else null
        playingSinceMs = since
        if (since != null && nowMs - since >= settledAfterMs) reloads = 0
    }

    private fun silentFor(nowMs: Long): Long {
        val progress = player.loadProgress()
        val since = silentSinceMs.takeIf { player.isStalled() && progress == lastProgress } ?: nowMs
        lastProgress = progress
        silentSinceMs = since
        return nowMs - since
    }

    private fun start(scope: CoroutineScope) {
        if (attempt?.isActive == true) return
        // Set here, not in the coroutine, which runs after the caller has drawn this
        // look: the button would flash "Play" for one look.
        state = RecoveryState.RECONNECTING
        attempt = scope.launch { bringBack() }
    }

    private fun stop() {
        attempt?.cancel()
        attempt = null
        state = RecoveryState.IDLE
    }

    private suspend fun bringBack() {
        // The last reload didn't hold. Wait before the next, longer each time.
        if (reloads > 0) delay(delayAfter(reloads - 1))
        var asked = 0
        while (reloads < maxReloads) {
            val answer = askForStream()
            when {
                answer == StreamAnswer.NONE -> delay(delayAfter(asked++))
                // Silent, not given up: check() ends this if the player carries on.
                !player.hasGivenUp() -> if (staysSilent()) return reload()
                answer == StreamAnswer.REFUSED -> break
                else -> return reload()
            }
        }
        viewerWatches = false
        state = RecoveryState.STOPPED
    }

    /** Waits out [graceMs]. False if the player gives up meanwhile, which needs no grace. */
    private suspend fun staysSilent(): Boolean {
        repeat((graceMs / GRACE_STEP_MS).toInt()) {
            delay(GRACE_STEP_MS)
            if (player.hasGivenUp()) return false
        }
        return true
    }

    /** The state stays [RecoveryState.RECONNECTING] until the stream plays; see [check]. */
    private suspend fun reload() {
        player.reloadAndPlay()
        // After the reload, as check() goes on looking at the old item until then.
        reloads++
        itemHasPlayed = false
        silentSinceMs = null
        playPressedOutside = false
    }

    private fun delayAfter(failures: Int): Duration = retryDelays[failures.coerceAtMost(retryDelays.lastIndex)]

    private companion object {
        const val GRACE_STEP_MS = 250L
    }
}

/** Asks for [url], a playlist of a few hundred bytes, to learn whether its server can be reached. */
internal suspend fun HttpClient.askForStream(url: String, timeout: Duration = 5.seconds): StreamAnswer = try {
    withTimeoutOrNull(timeout) {
        prepareGet(url).execute { response ->
            when {
                response.status.isSuccess() -> StreamAnswer.SERVED
                response.status in TRY_LATER || response.status.value >= 500 -> StreamAnswer.NONE
                else -> StreamAnswer.REFUSED
            }
        }
    } ?: StreamAnswer.NONE
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    StreamAnswer.NONE
}

private val TRY_LATER = setOf(HttpStatusCode.RequestTimeout, HttpStatusCode.TooManyRequests)
