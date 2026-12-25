package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/**
 * Backgrounding policy: while the player screen can't be seen, the service player
 * downloads only the audio.
 *
 * This only publishes the screen's item, and whether it can be seen, to
 * [PlayerScreenStream]. [PlaybackService] does the swapping ([followPlayerScreen]), because
 * Android may destroy the stopped activity, and this composition with it, before the grace
 * period is over.
 *
 * Disabling the video track doesn't get there. ExoPlayer drops the audio-only variants
 * from a multivariant playlist that also lists video variants ("likely to be audio
 * only", in `HlsMediaPeriod`). With video disabled mid-play it goes on adapting between
 * the video variants, just for the audio muxed into them: on a good network that is 720p,
 * about 1 Mbps downloaded and never decoded. So while the screen is hidden this swaps the item
 * to the `_aac` rendition's chunklist, played as its own media playlist (~51 kbps, as
 * [carPlaybackUri] does for the car), and swaps back to the ladder when it is seen again.
 *
 * - **Seen** means the activity is at least started: resumed, or paused in PiP, which
 *   shows video on Android. Stopped is a locked phone, another app in front, or a
 *   dismissed PiP window.
 * - The swap to audio waits [BACKGROUND_SWAP_GRACE], so a trip to Recents and back
 *   doesn't re-buffer the stream twice. The swap back happens at once.
 * - Both swaps resolve the ladder again first. The synthesized playlist pins Wowza's
 *   per-session `w` chunklist tokens, and none of the URLs the swap needs were fetched
 *   since the last resolution: ExoPlayer never loads the dropped `_aac` variant, and
 *   the video variants sit idle while the audio plays.
 * - Position carries over as the window position. The siblings are segment-aligned
 *   nDVR playlists that grow from the same start, so a position means the same moment
 *   in each. A live viewer keeps it on the way to the audio, whose playlist runs some 6 s
 *   behind the video's: its own live position would repeat what they just heard. Coming
 *   back, they go to the video's live position, which makes up for what the swaps cost.
 * - With no audio rendition (a download played offline, a stream with no ladder), or
 *   when the resolution fails, it falls back to disabling the video track, which saves
 *   decode but not data.
 * - A car takes playback over when the phone starts projecting to Android Auto
 *   ([CarProjection]), or when the car picks an event from its list. `handOverToCar`
 *   disables video and the car plays its own audio-only item. While the phone projects, the
 *   screen counts as hidden, so it never takes video back in the car. Once the car is gone
 *   and the screen is seen, video is enabled and the screen's ladder replaces the car's
 *   item: at the car's position when it plays the same event, or where the screen's stream
 *   was when the car replaced it, because the screen on display is still this event's.
 * - A screen that is seen drops to the same audio when the link can't carry any picture, and
 *   gets the ladder back once it can. [SoundOnlyFallback] decides that.
 */
@Composable
internal fun BackgroundAudioPolicy(
    result: LadderMediaSourceBuilder.ItemResult,
    sourceUrl: String,
    reloadToken: Int,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Keyed like the screen's own setMediaItem effect: a reload sets a new item from scratch,
    // and the swapper starts over from it.
    DisposableEffect(result, sourceUrl, reloadToken, lifecycle) {
        val stream = PlayerScreenStream.Stream(sourceUrl, result)
        PlayerScreenStream.show(stream, seen = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> PlayerScreenStream.setSeen(stream, true)
                Lifecycle.Event.ON_STOP -> PlayerScreenStream.setSeen(stream, false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            PlayerScreenStream.setSeen(stream, false)
        }
    }
}

/**
 * Whether the screen's video can be seen: its activity is [started], and the phone isn't
 * projecting to a car. Connected to a car, the screen counts as hidden whatever its
 * lifecycle: the service has given playback to the car's audio-only item, and the ladder
 * comes back only once the car is gone and the screen is seen.
 */
internal fun screenSeen(started: Flow<Boolean>, inCar: Flow<Boolean>): Flow<Boolean> =
    combine(started, inCar) { isStarted, isInCar -> isStarted && !isInCar }

/** How long the screen stays hidden before the stream drops to audio only. */
internal val BACKGROUND_SWAP_GRACE: Duration = 5.seconds

/** The screen's stream: the ladder it shows, and the audio-only chunklist it hides behind. */
internal data class ScreenStream(
    val mediaId: String?,
    val ladderUri: String,
    val audioOnlyUri: String?,
) {
    companion object {
        fun of(result: LadderMediaSourceBuilder.ItemResult, mediaId: String?): ScreenStream =
            ScreenStream(mediaId, ladderUri = result.mediaItemUri, audioOnlyUri = result.audioOnlyUri())
    }
}

/** What the service player has loaded, as far as the swap decision needs to know. */
internal data class NowPlaying(
    val mediaId: String?,
    val uri: String?,
    val playbackState: Int,
    val positionMs: Long,
    val durationMs: Long,
    val isLive: Boolean,
    /** Where live playback starts, as [Player.livePositionMs] gives it. */
    val livePositionMs: Long = C.TIME_UNSET,
    val playWhenReady: Boolean = true,
    /** The [PlaybackException.errorCode] the player failed with, or null while it hasn't. */
    val errorCode: Int? = null,
)

internal fun Player.nowPlaying(): NowPlaying {
    val item = currentMediaItem
    return NowPlaying(
        mediaId = item?.mediaId?.takeIf { it.isNotEmpty() },
        uri = item?.localConfiguration?.uri?.toString(),
        playbackState = playbackState,
        positionMs = currentPosition,
        durationMs = duration,
        isLive = isCurrentMediaItemLive,
        livePositionMs = livePositionMs(),
        playWhenReady = playWhenReady,
        errorCode = playerError?.errorCode,
    )
}

internal sealed interface SwapDecision {
    /** Leave the player alone: what it plays isn't the screen's to change. */
    data object None : SwapDecision

    /** No audio-only item to swap to: stop decoding video, at least. */
    data object DisableVideoTrack : SwapDecision

    /** The ladder is still loaded: just make sure video is on. */
    data object RestoreVideoTrack : SwapDecision

    /** Play the audio-only chunklist from [startPositionMs]; null is the default position. */
    data class AudioOnly(val startPositionMs: Long?) : SwapDecision

    /** Play the ladder again from [startPositionMs]; null is the default position. */
    data class Ladder(val startPositionMs: Long?) : SwapDecision
}

/** What to do once the screen has been hidden for the grace period. */
internal fun decideWhenHidden(stream: ScreenStream, now: NowPlaying): SwapDecision = when {
    // The car (or anyone else) already replaced the item: it is playing audio only.
    now.uri != stream.ladderUri -> SwapDecision.None
    stream.audioOnlyUri == null -> SwapDecision.DisableVideoTrack
    // An idle player is one that failed or was stopped, and an ended one has nothing
    // left to download. Swapping either would restart loading in the background.
    now.playbackState != Player.STATE_BUFFERING && now.playbackState != Player.STATE_READY ->
        SwapDecision.DisableVideoTrack
    else -> SwapDecision.AudioOnly(audioPositionMs(now))
}

/**
 * What to do when the screen is seen again. [handoffPositionMs] is where the screen's
 * stream was when something else replaced it, for a car that has moved to another event.
 */
internal fun decideWhenVisible(
    stream: ScreenStream,
    now: NowPlaying,
    handoffPositionMs: Long?,
): SwapDecision = when {
    now.uri == null && now.mediaId == null -> SwapDecision.RestoreVideoTrack
    // Failed or stopped: the screen's error overlay and its Retry take it from here.
    // Re-preparing on the user's behalf could start a stopped stream playing again.
    now.playbackState == Player.STATE_IDLE -> SwapDecision.RestoreVideoTrack
    now.uri == stream.ladderUri -> SwapDecision.RestoreVideoTrack
    now.uri == stream.audioOnlyUri -> SwapDecision.Ladder(resumePositionMs(now))
    stream.mediaId != null && now.mediaId == stream.mediaId -> SwapDecision.Ladder(resumePositionMs(now))
    else -> SwapDecision.Ladder(handoffPositionMs)
}

/**
 * The window position to resume [now] from in the ladder, or null for its live position: a
 * live viewer stays live, rather than falling behind by however long the swap took. One who
 * had gone back, or paused, keeps their place.
 */
internal fun resumePositionMs(now: NowPlaying): Long? {
    val position = audioPositionMs(now) ?: return null
    if (!now.isLive || !now.playWhenReady) return position
    return if (watchingLive(position.asSeconds(), now.livePositionMs.asSeconds())) null else position
}

/**
 * The window position to resume [now] from in the audio-only rendition: always the same
 * place, as [BackgroundAudioPolicy] explains. Null, for the default position, only when a
 * live stream hasn't loaded far enough to say where it is.
 */
internal fun audioPositionMs(now: NowPlaying): Long? =
    if (now.isLive && now.livePositionMs == C.TIME_UNSET) null else now.positionMs.coerceAtLeast(0L)

/**
 * Carries out the policy described on [BackgroundAudioPolicy] for one screen item.
 *
 * Every decision is made twice around the network call: once to see whether a
 * resolution is needed at all, and again after it against the player as it is then, so
 * the position is current and a car that took over in the meantime is left alone. The
 * player is changed only after the last suspension point, so a cancelled swap changes
 * nothing.
 *
 * While following, it also watches for anyone else replacing the screen's stream, as a car
 * does from its browse list, and keeps where that stream was at that moment. That is where
 * the screen reclaims its event if the car has moved to another one. The swap can't record
 * it at the hide: the car may take over while the screen is in front, and an audio-only
 * stream plays on after the hide until the car replaces it.
 */
internal class BackgroundAudioSwapper(
    private val player: Player,
    initial: LadderMediaSourceBuilder.ItemResult,
    /** The session item for a URI, with the screen's title and media ID whatever it plays. */
    private val itemFor: (uri: String) -> MediaItem,
    /** Resolves the ladder again for fresh `w` tokens. No renditions means no ladder. */
    private val resolveLadder: suspend () -> LadderMediaSourceBuilder.ItemResult,
) {
    private val mediaId: String? = itemFor(initial.mediaItemUri).mediaId.takeIf { it.isNotEmpty() }
    private var stream: ScreenStream = ScreenStream.of(initial, mediaId)

    /** Where the screen's stream was when something else replaced it; null when it wasn't. */
    private var handoffPositionMs: Long? = null

    /**
     * The screen's stream as of the player's last events, while it is the current item.
     * A replacement reports the old position but not whether that item was live, which
     * decides whether reclaiming it should go to the live edge.
     */
    private var lastOwn: NowPlaying? = null

    private val takeoverWatch = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val own = lastOwn ?: return
            // The swapper's own swaps replace one of the screen's items with another.
            if (isOwn(player.nowPlaying())) return
            handoffPositionMs = resumePositionMs(own.copy(positionMs = oldPosition.positionMs))
            lastOwn = null
        }

        override fun onEvents(player: Player, events: Player.Events) {
            lastOwn = player.nowPlaying().takeIf(::isOwn)
        }
    }

    /**
     * Whether the player has the screen's audio-only item loaded (true) or its ladder (false).
     * Null when what it plays isn't the screen's.
     */
    val playsSoundOnly: Boolean?
        get() = when (player.nowPlaying().uri) {
            null -> null
            stream.audioOnlyUri -> true
            stream.ladderUri -> false
            else -> null
        }

    /**
     * Follows [visible] until cancelled, and [tooSlow], which says that the link can't carry
     * any picture ([SoundOnlyFallback]). The first value only makes sure video is on, as
     * the screen has just set its own item: that clears a flag a car left behind.
     */
    suspend fun follow(
        visible: Flow<Boolean>,
        grace: Duration = BACKGROUND_SWAP_GRACE,
        tooSlow: Flow<Boolean> = flowOf(false),
    ) {
        lastOwn = player.nowPlaying().takeIf(::isOwn)
        player.addListener(takeoverWatch)
        try {
            var firstLook = true
            combine(visible, tooSlow, ::Pair).distinctUntilChanged().collectLatest { (isVisible, isTooSlow) ->
                val first = firstLook
                firstLook = false
                when {
                    !isVisible -> {
                        delay(grace)
                        onHidden()
                    }
                    isTooSlow -> onTooSlow()
                    else -> onVisible(firstLook = first)
                }
            }
        } finally {
            player.removeListener(takeoverWatch)
        }
    }

    suspend fun onHidden() {
        val fresh = if (decideWhenHidden(stream, player.nowPlaying()) is SwapDecision.AudioOnly) {
            freshStream()
        } else {
            null
        }
        applyHidden(decideWhenHidden(stream, player.nowPlaying()), audioOnly = fresh)
    }

    /**
     * Drops to the sound under a screen that is seen. Unlike [onHidden], it leaves the ladder
     * alone when there is no sound to be had: disabling video would take away what picture
     * there is and download just as much.
     */
    suspend fun onTooSlow() {
        if (decideWhenHidden(stream, player.nowPlaying()) !is SwapDecision.AudioOnly) return
        val fresh = freshStream()?.takeIf { it.audioOnlyUri != null } ?: return
        val decision = decideWhenHidden(stream, player.nowPlaying())
        if (decision is SwapDecision.AudioOnly) applyHidden(decision, audioOnly = fresh)
    }

    suspend fun onVisible(firstLook: Boolean = false) {
        val needsLadder = !firstLook &&
            decideWhenVisible(stream, player.nowPlaying(), handoffPositionMs) is SwapDecision.Ladder
        val fresh = if (needsLadder) freshStream() else null
        player.setVideoTrackDisabled(false)
        if (needsLadder) {
            val decision = decideWhenVisible(stream, player.nowPlaying(), handoffPositionMs)
            if (decision is SwapDecision.Ladder) {
                // A failed resolution still has the ladder it started with. Its tokens may be
                // stale, and if they are, the error overlay's Retry resolves from scratch.
                val target = fresh ?: stream
                stream = target
                player.playFrom(itemFor(target.ladderUri), decision.startPositionMs)
            }
        }
        // Back on its own stream, the screen has nothing left to reclaim: a hand-off kept
        // now would be stale by the time a car next takes over.
        if (isOwn(player.nowPlaying())) handoffPositionMs = null
    }

    private fun applyHidden(decision: SwapDecision, audioOnly: ScreenStream?) {
        when (decision) {
            is SwapDecision.AudioOnly -> {
                val audioUri = audioOnly?.audioOnlyUri
                if (audioOnly == null || audioUri == null) {
                    player.setVideoTrackDisabled(true)
                } else {
                    stream = audioOnly
                    player.playFrom(itemFor(audioUri), decision.startPositionMs)
                }
            }
            SwapDecision.DisableVideoTrack -> player.setVideoTrackDisabled(true)
            else -> Unit
        }
    }

    private fun isOwn(now: NowPlaying): Boolean =
        now.uri != null && (now.uri == stream.ladderUri || now.uri == stream.audioOnlyUri)

    private suspend fun freshStream(): ScreenStream? =
        resolveLadder().takeIf { it.renditions != null }?.let { ScreenStream.of(it, mediaId) }
}

/** Replaces the item, keeping play/pause as it was. A null position is the default one. */
internal fun Player.playFrom(item: MediaItem, startPositionMs: Long?) {
    if (startPositionMs == null) {
        setMediaItem(item, /* resetPosition = */ true)
    } else {
        setMediaItem(item, startPositionMs)
    }
    prepare()
}

/** Whether video decoding is off, as a car's item and the no-ladder fallback leave it. */
internal val Player.videoTrackDisabled: Boolean
    get() = C.TRACK_TYPE_VIDEO in trackSelectionParameters.disabledTrackTypes

/** Turns video decoding off or on, without a track reselection when nothing changes. */
internal fun Player.setVideoTrackDisabled(disabled: Boolean) {
    val parameters = trackSelectionParameters
    if (parameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO) == disabled) return
    trackSelectionParameters = parameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled)
        .build()
}
