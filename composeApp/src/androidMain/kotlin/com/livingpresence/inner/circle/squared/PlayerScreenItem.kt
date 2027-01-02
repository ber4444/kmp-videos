package com.livingpresence.inner.circle.squared

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player

/**
 * How the player screen's item starts when the screen sets it.
 *
 * Usually from the default position, playing. But Android may destroy a backgrounded
 * activity while the service plays on, and Navigation brings the player screen back when
 * the viewer returns. The recreated screen resolves its event again and sets it, and that
 * event is the one the service is still playing: starting it over would throw away however
 * far the viewer had listened with the screen gone. So when the service is already playing
 * the screen's event, the screen's item carries on from the service's position, with
 * play/pause left as it was. Opening an event the car is playing does the same.
 *
 * Retry after a lost connection, or a decoder that Android took away, carries on too
 * ([Recover]). Nothing was wrong at that position, and someone an hour into a concert
 * shouldn't have to find their place again.
 */
internal sealed interface ScreenStart {
    /** Start the item from its default position, and play. */
    data object Fresh : ScreenStart

    /** Carry on at [positionMs], as [resumePositionMs] gives it: null is the live position. */
    data class Continue(val positionMs: Long?) : ScreenStart

    /**
     * Set the item again at [positionMs], as [resumePositionMs] gives it, and play. For a
     * player that failed for want of a connection or a decoder: it has to be prepared again
     * even with the very stream it failed on, and the viewer pressed Retry to hear it.
     */
    data class Recover(val positionMs: Long?) : ScreenStart
}

/**
 * [ScreenStart] for an item with [mediaId] over what the service player has now.
 *
 * A player that failed for want of a connection carries on where it stopped: the position
 * is fine, it was the connection that wasn't. That covers Media3's own limit too, which
 * fails a player that has buffered for 10 minutes without getting anywhere, the way a
 * longer outage ends despite [LostLinkPolicy]. A live viewer goes back to live.
 *
 * So does one whose decoder Android kept taking away until [DecoderRecovery] gave up. One
 * that failed by itself is another matter, as the stream may be what it can't decode.
 *
 * Any other failure starts fresh: carrying its position over would put a Retry back where
 * the stream failed. So does a stopped player, and a finished one has nowhere to carry on
 * from.
 */
internal fun screenStart(now: NowPlaying, mediaId: String?): ScreenStart = when {
    mediaId == null || now.mediaId != mediaId -> ScreenStart.Fresh
    now.playbackState == Player.STATE_BUFFERING || now.playbackState == Player.STATE_READY ->
        ScreenStart.Continue(resumePositionMs(now))
    now.playbackState == Player.STATE_IDLE &&
        (now.errorCode in CARRY_ON_ERROR_CODES || (now.isLive && now.errorCode in LIVE_CARRY_ON_ERROR_CODES)) ->
        ScreenStart.Recover(resumePositionMs(now))
    else -> ScreenStart.Fresh
}

/**
 * Errors that say the connection failed, or Android took the decoder away, not that the
 * stream failed at that position.
 *
 * [PlaybackException.ERROR_CODE_TIMEOUT] is what Media3 fails a player with after 10 minutes
 * of buffering (`DEFAULT_STUCK_BUFFERING_DETECTION_TIMEOUT_MS`). Here that means a connection
 * that never came back: [LostLinkPolicy] waits only for loads that fail for want of one, and
 * leaves any other load error to Media3's limits, which fail sooner and with its own code.
 *
 * Only codes go in here, because the screen's player is a controller, and the cause of an
 * error doesn't reach it from the service intact.
 */
private val CARRY_ON_ERROR_CODES = setOf(
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_TIMEOUT,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
)

/**
 * For a live event also what a server under load answers with, or a playlist that has stopped
 * growing ends in. [LiveRecovery] loads the event again by itself then, perhaps many times,
 * and someone who had gone back an hour mustn't be thrown to the live edge by it.
 */
private val LIVE_CARRY_ON_ERROR_CODES = setOf(
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
)

/**
 * Sets the player screen's [item] as [screenStart] says. Carrying on with the very stream
 * already playing leaves it alone rather than re-buffer it at the same place.
 */
internal fun Player.openScreenItem(item: MediaItem) {
    val now = nowPlaying()
    when (val start = screenStart(now, item.mediaId.takeIf { it.isNotEmpty() })) {
        ScreenStart.Fresh -> {
            setMediaItem(item)
            prepare()
            playWhenReady = true
        }
        is ScreenStart.Continue ->
            if (now.uri != item.localConfiguration?.uri?.toString()) playFrom(item, start.positionMs)
        is ScreenStart.Recover -> {
            playFrom(item, start.positionMs)
            playWhenReady = true
        }
    }
}
