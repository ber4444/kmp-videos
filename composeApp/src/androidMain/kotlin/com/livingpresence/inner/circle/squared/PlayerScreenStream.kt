package com.livingpresence.inner.circle.squared

import androidx.media3.common.Player
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * What the player screen plays and whether it can be seen, for the whole process.
 *
 * [PlaybackService] follows it to stop downloading video nobody sees
 * ([BackgroundAudioSwapper]). The screen can't do that itself, because Android may destroy
 * a stopped activity at any time, and its composition goes with it. That left the service
 * playing the ladder, video and all, whenever the activity went within
 * [BACKGROUND_SWAP_GRACE] of being hidden.
 *
 * So a screen that is disposed of only stops being seen. Its stream stays published, since
 * the service goes on playing it, until the viewer closes the player or another screen
 * publishes its own.
 */
internal object PlayerScreenStream {

    /**
     * One screen's item: [result] as it was resolved from [sourceUrl], the feed entry's URL.
     * Compared by identity, so that a reload that resolved to the same thing, or a screen
     * rebuilt over the same event, starts the swapper over from its own item.
     */
    class Stream(val sourceUrl: String, val result: LadderMediaSourceBuilder.ItemResult)

    /** [stream], and whether its screen can be seen. One value, so neither is ever read stale. */
    data class State(val stream: Stream, val seen: Boolean)

    private val current = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = current.asStateFlow()

    fun show(stream: Stream, seen: Boolean) {
        current.value = State(stream, seen)
    }

    /** Reports [stream]'s screen seen or hidden. Too late, once another screen has published. */
    fun setSeen(stream: Stream, seen: Boolean) {
        val now = current.value ?: return
        if (now.stream === stream) current.value = now.copy(seen = seen)
    }

    /** The viewer closed the player: there is nothing left to swap. */
    fun close() {
        current.value = null
    }
}

/**
 * Follows the player screen for [this] player, the service's own: the audio-only chunklist
 * while the screen is hidden, the ladder again when it is seen. Suspends until cancelled.
 * Call it on the player's thread.
 *
 * With [link], a seen screen drops to the audio too while the link is too slow for any
 * picture ([SoundOnlyFallback]).
 *
 * @param resolve resolves a feed entry's URL again, as the player screen does.
 */
internal suspend fun Player.followPlayerScreen(
    screen: Flow<PlayerScreenStream.State?>,
    inCar: Flow<Boolean>,
    link: LinkGauge? = null,
    resolve: suspend (sourceUrl: String) -> LadderMediaSourceBuilder.ItemResult,
) {
    screen.map { it?.stream }.distinctUntilChanged().collectLatest { stream ->
        if (stream == null) return@collectLatest
        val resolveLadder = suspend {
            // Cancellation is let through, so a swap that is called off mid-probe ends
            // there. Any other failure means no ladder, which the swapper falls back from.
            runCatchingNonCancellation { resolve(stream.sourceUrl) }
                .getOrElse { LadderMediaSourceBuilder.ItemResult(stream.sourceUrl, renditions = null) }
        }
        val swapper = BackgroundAudioSwapper(
            player = this,
            initial = stream.result,
            itemFor = { uri -> playbackMediaItem(uri = uri, sourceUrl = stream.sourceUrl) },
            resolveLadder = resolveLadder,
        )
        coroutineScope {
            val seen = screenSeen(
                started = screen.map { it != null && it.stream === stream && it.seen },
                inCar = inCar,
            ).stateIn(this)
            val tooSlow = MutableStateFlow(false)
            // Only a ladder with sound of its own has something to fall back to.
            val lowestVideoTier = stream.result.renditions?.lowestVideoTier
            if (link != null && lowestVideoTier != null && stream.result.audioOnlyUri() != null) {
                launch {
                    SoundOnlyFallback(lowestVideoTier.bandwidthBitsPerSecond)
                        .follow(this@followPlayerScreen, swapper, seen, tooSlow, link, resolveLadder)
                }
            }
            swapper.follow(seen, tooSlow = tooSlow)
        }
    }
}
