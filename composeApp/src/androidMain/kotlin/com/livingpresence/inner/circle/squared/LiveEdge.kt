package com.livingpresence.inner.circle.squared

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline

/**
 * Where live playback starts in the current item, or [C.TIME_UNSET] when it isn't live or
 * hasn't loaded.
 *
 * Use this, not the end of the window, to tell whether someone is watching live. Media3
 * keeps its distance from the newest segment, 12 s on our video and 10 s on the audio, so
 * nobody watching live is ever within a few seconds of the end.
 */
internal fun Player.livePositionMs(): Long {
    val timeline = currentTimeline
    if (timeline.isEmpty) return C.TIME_UNSET
    val window = timeline.getWindow(currentMediaItemIndex, Timeline.Window())
    return if (window.isLive && !window.isPlaceholder) window.defaultPositionMs else C.TIME_UNSET
}

/** A Media3 position or live position, in ms, as the seconds [LiveEdgeKeeper] takes. */
internal fun Long.asSeconds(): Double = this / 1000.0

/**
 * Decides when playback that fell behind during a lost connection goes back to live.
 *
 * The player waits through a lost connection and plays on from where it stopped
 * ([LostLinkPolicy]). On a live event that leaves the viewer behind by the length of the
 * outage, and they may not know it: five minutes, after a five-minute one.
 *
 * Whether they were live is [LiveEdgeKeeper]'s rule, shared with iOS. This feeds it what
 * only Media3 knows: the live position at each refresh of the playlist, the viewer's seeks
 * and pauses, and the outage itself.
 *
 * Only an outage counts, seen as the live position moving by [outageMs] or more at once. It
 * normally moves by 4 s. On a link that is merely slow, playback falls behind bit by bit. It
 * is left there, because jumping ahead would throw away the buffer it needs.
 */
internal class LiveCatchUp(private val outageMs: Long = 10_000L) {
    private var keeper = LiveEdgeKeeper()
    private var lastLivePositionMs: Long? = null

    /** Another item was set. */
    fun itemChanged() {
        keeper = LiveEdgeKeeper()
        lastLivePositionMs = null
    }

    /** Someone paused. What they paused has to be there when they press play. */
    fun paused() = keeper.paused()

    /** Someone moved to [positionMs]. */
    fun moved(positionMs: Long, livePositionMs: Long) =
        keeper.moved(positionMs.asSeconds(), livePositionMs.takeUnless { it == C.TIME_UNSET }?.asSeconds())

    /** The playlist was refreshed. Returns whether to go back to live now. */
    fun refreshed(positionMs: Long, livePositionMs: Long, playWhenReady: Boolean): Boolean {
        if (livePositionMs == C.TIME_UNSET) return false
        val previousMs = lastLivePositionMs
        lastLivePositionMs = livePositionMs
        val position = positionMs.asSeconds()
        val live = livePositionMs.asSeconds()
        // Judged against the live position from before the outage: during it the one the
        // player knew stood still, and playback ran on past it through the buffer.
        val catchUp = previousMs != null &&
            livePositionMs - previousMs >= outageMs &&
            !watchingLive(position, live) &&
            keeper.returnsToLive(position, previousMs.asSeconds(), paused = !playWhenReady)
        // Media3 knows its position as soon as its live position, so every refresh counts,
        // paused or not: [paused] covers the pause itself.
        keeper.look(position, live, playing = true)
        // The player is about to be at the live position.
        if (catchUp) keeper.moved(live, live)
        return catchUp
    }
}

/**
 * Keeps someone who is watching live there through a lost connection, as [LiveCatchUp]
 * decides. For the service's player, so that it holds on the phone, with the screen off and
 * in the car alike. Call it on the player's thread.
 */
internal fun Player.keepLive(catchUp: LiveCatchUp = LiveCatchUp()) {
    val player = this
    addListener(
        object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = catchUp.itemChanged()

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) catchUp.paused()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    catchUp.moved(newPosition.positionMs, player.livePositionMs())
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (catchUp.refreshed(player.currentPosition, player.livePositionMs(), player.playWhenReady)) {
                    player.seekToDefaultPosition()
                }
            }
        },
    )
}
