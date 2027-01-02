package com.livingpresence.inner.circle.squared

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import kotlinx.coroutines.delay

/** How the video frame is fitted into the player surface. */
internal enum class ResizeMode { FIT, FILL, ZOOM }

/**
 * The snapshot of player state the UI renders from. Hoisted out of the
 * composable so [PlatformPlayerScreen] stays declarative and the state is
 * unit-testable with a fake player.
 */
internal class PlayerState {
    var currentPosition by mutableLongStateOf(0L)
        internal set
    var duration by mutableLongStateOf(0L)
        internal set
    var isSeekable by mutableStateOf(false)
        internal set
    var isLive by mutableStateOf(false)
        internal set
    var isPlaying by mutableStateOf(false)
        internal set
    var isBuffering by mutableStateOf(false)
        internal set

    /**
     * Whether the button pauses: playing, or waiting for media with play pressed. A wait for
     * a lost connection can be long ([LostLinkPolicy]), and the viewer must be able to call
     * it off.
     */
    var canPause by mutableStateOf(false)
        internal set
    var videoSize by mutableStateOf(VideoSize.UNKNOWN)
        internal set

    /** Pixel-aspect-ratio-corrected display aspect ratio; 16:9 until measured. */
    var videoAspectRatio by mutableFloatStateOf(16f / 9f)
        internal set

    /** True once the first frame has rendered (controls the buffering spinner). */
    var firstFrameRendered by mutableStateOf(false)
        internal set

    var resizeMode by mutableStateOf(ResizeMode.FIT)

    private val behindLive = BehindLive()

    /**
     * Seconds behind live to tell the viewer, or null. [BehindLive] decides, from the
     * position and the live position ([livePositionMs]), the edge Jump to live goes to.
     */
    var behindLiveSeconds by mutableStateOf<Double?>(null)
        private set

    /**
     * Takes one look at [player] for [BehindLive], which the caller repeats every half
     * second or so. Polled, because playback moves on between events and the live position
     * moves with each refresh of the playlist.
     */
    internal fun followBehindLive(player: Player) {
        val live = player.livePositionMs().takeUnless { it == C.TIME_UNSET }?.asSeconds()
        behindLiveSeconds = behindLive.look(player.currentPosition.asSeconds(), live)
    }

    private val slowLink = SlowLinkMonitor()

    /** What [slowLink] says about the last look at the player. [linkNotice] is what to show. */
    private var slowLinkNotice by mutableStateOf(SlowLinkNotice.NONE)

    /**
     * Takes one look at [player] for [SlowLinkMonitor], which the caller repeats every half
     * second or so: a stall sends one event as it begins, and none as it drags on.
     *
     * A wait for a lost connection ([linkLost]) has its own notice and doesn't count as a
     * stall. The count starts over when the connection returns, so that "Slow connection"
     * doesn't flash up in the second or two before playback carries on.
     *
     * The monitor's answer, whether to play from the buffer now, is for AVPlayer alone.
     * ExoPlayer resumes by itself as soon as it has enough loaded.
     */
    internal fun followSlowLink(player: Player, nowMs: Long, linkLost: Boolean) {
        val sample = PlayerSample(
            nowMs = nowMs,
            wantsToPlay = player.playWhenReady,
            isPlaying = player.isPlaying,
            isStalled = player.playbackState == Player.STATE_BUFFERING && !linkLost,
            // Only for telling the audio-only tier apart, which [SlowLinkSound] does here. A
            // bitrate of 0 is an unknown one.
            videoFrameRate = 0f,
            indicatedBitrate = 0.0,
            bufferedAheadSeconds = (player.bufferedPosition - player.currentPosition)
                .coerceAtLeast(0L) / 1000.0,
        )
        slowLink.update(sample, renditions = null)
        slowLinkNotice = slowLink.notice
    }

    /**
     * The notice to show over the picture. A lost connection outranks a slow one, and the
     * error overlay ([hasFailed]) speaks for itself. Until the first frame there is a spinner
     * in the same place, so a slow start says nothing, unless it came down to [soundOnly].
     */
    internal fun linkNotice(linkLost: Boolean, soundOnly: Boolean, hasFailed: Boolean): SlowLinkNotice = when {
        hasFailed -> SlowLinkNotice.NONE
        linkLost && isBuffering && canPause ->
            if (LostLink.serverIsBusy) SlowLinkNotice.SERVER_BUSY else SlowLinkNotice.RECONNECTING
        // Nothing plays during a stall, sound included, so it outranks sound only.
        firstFrameRendered && slowLinkNotice != SlowLinkNotice.NONE -> slowLinkNotice
        soundOnly -> SlowLinkNotice.SOUND_ONLY
        else -> SlowLinkNotice.NONE
    }

    /** Tracks the player via [Player.Listener]. The caller removes it when unbinding. */
    internal fun bind(player: Player): Player.Listener {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                isSeekable = player.isCurrentMediaItemSeekable
                isLive = player.isCurrentMediaItemLive
                isPlaying = player.isPlaying
                isBuffering = player.playbackState == Player.STATE_BUFFERING
                canPause = isPlaying || (isBuffering && player.playWhenReady)
                duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L

                val size = player.videoSize
                if (size.width > 0 && size.height > 0) {
                    videoSize = size
                    videoAspectRatio =
                        (size.width * size.pixelWidthHeightRatio) / size.height.toFloat()
                    firstFrameRendered = true
                }
            }
        }
        player.addListener(listener)
        return listener
    }
}

/**
 * Remembers a [PlayerState] bound to [player] for the composition's lifetime,
 * polling position, [SlowLinkMonitor] and [BehindLive] every [pollIntervalMs] (the listener
 * is push-based for everything *except* smooth position updates, how long a stall lasts and
 * how far behind live playback is, which need polling). [clock] is in milliseconds, from any
 * starting point.
 */
@Composable
internal fun rememberPlayerState(
    player: Player?,
    pollIntervalMs: Long = 500L,
    clock: () -> Long = SystemClock::elapsedRealtime,
): PlayerState {
    val state = remember(player) { PlayerState() }

    DisposableEffect(player) {
        val listener = player?.let(state::bind)
        onDispose {
            if (listener != null) player.removeListener(listener)
        }
    }

    // Smooth position/duration polling — the listener handles discrete events.
    LaunchedEffect(player, state) {
        if (player == null) return@LaunchedEffect
        while (true) {
            state.isSeekable = player.isCurrentMediaItemSeekable
            state.isLive = player.isCurrentMediaItemLive
            state.duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
            state.currentPosition = player.currentPosition.coerceAtLeast(0L)
            state.followSlowLink(player, nowMs = clock(), linkLost = LostLink.isLost.value)
            state.followBehindLive(player)
            delay(pollIntervalMs)
        }
    }

    return state
}
