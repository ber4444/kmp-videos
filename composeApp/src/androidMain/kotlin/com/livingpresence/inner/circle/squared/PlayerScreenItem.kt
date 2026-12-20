package com.livingpresence.inner.circle.squared

import androidx.media3.common.MediaItem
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
 */
internal sealed interface ScreenStart {
    /** Start the item from its default position, and play. */
    data object Fresh : ScreenStart

    /** Carry on at [positionMs], as [resumePositionMs] gives it: null is the live position. */
    data class Continue(val positionMs: Long?) : ScreenStart
}

/**
 * [ScreenStart] for an item with [mediaId] over what the service player has now. A stopped
 * or failed player starts fresh: carrying its position over would put a Retry back where
 * the stream failed, and a finished one has nowhere to carry on from.
 */
internal fun screenStart(now: NowPlaying, mediaId: String?): ScreenStart = when {
    mediaId == null || now.mediaId != mediaId -> ScreenStart.Fresh
    now.playbackState != Player.STATE_BUFFERING && now.playbackState != Player.STATE_READY -> ScreenStart.Fresh
    else -> ScreenStart.Continue(resumePositionMs(now))
}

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
    }
}
