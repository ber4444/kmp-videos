package com.livingpresence.inner.circle.squared

import android.content.Context
import android.os.SystemClock
import androidx.car.app.connection.CarConnection
import androidx.media3.common.Player
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Whether the phone is projecting to a car through Android Auto, for the whole process.
 *
 * While it is, the app plays audio only, whoever starts playback:
 * - A video playing when the phone connects goes to the car's audio-only rendition at the
 *   same position, as if the car had picked it ([CarLibraryCallback.onCarConnected]).
 * - A video opened on the phone while connected plays as audio the same way
 *   ([CarLibraryCallback.onAddMediaItems]).
 * - Captions stay off, the player screen doesn't take its video back, and it doesn't
 *   shrink into PiP ([BackgroundAudioPolicy]).
 *
 * Video comes back once the car disconnects and the player screen is seen.
 *
 * Android Auto takes the audio focus as it connects, which pauses the player. Playback that
 * paused that way plays on by itself ([CarFocusResume]).
 *
 * Android Auto publishes its state through a content provider that [CarConnection] reads.
 * It reports projection for any app, so it fits a media app with no car-app screens.
 */
internal object CarProjection {
    private val state = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = state.asStateFlow()
    private var watching = false

    /** Starts following Android Auto's state, once per process. Main thread only. */
    fun watch(context: Context) {
        if (watching) return
        watching = true
        CarConnection(context.applicationContext).type.observeForever { type ->
            state.value = type == CarConnection.CONNECTION_TYPE_PROJECTION
        }
    }
}

/**
 * Follows the car's connection for [this] player, the session's: hands what plays to the car
 * through [onConnected] as each connection starts, and plays on after Android Auto pauses it
 * ([CarFocusResume]). Suspends until cancelled. Call it on the player's thread.
 */
internal suspend fun Player.followCarConnection(
    connected: Flow<Boolean>,
    onConnected: (Player) -> Unit,
    focusResume: CarFocusResume = CarFocusResume(),
) {
    val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (focusResume.onPlayWhenReadyChanged(playWhenReady, reason)) playOnAfterCarFocus()
        }
    }
    addListener(listener)
    try {
        connected.collect { isConnected ->
            if (isConnected) onConnected(this)
            if (focusResume.onConnectionChanged(isConnected)) playOnAfterCarFocus()
        }
    } finally {
        removeListener(listener)
    }
}

/** Plays on, unless the player was stopped or finished since it paused. */
private fun Player.playOnAfterCarFocus() {
    if (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY) play()
}

/**
 * Tells when to play on after Android Auto takes the audio focus as it connects.
 *
 * Android Auto claims the audio focus for good as it starts projecting. On a Pixel 7a with
 * the Desktop Head Unit, that came under a second after it reported the connection. The
 * player handles audio focus, so it pauses on that loss
 * ([Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS]). The car's audio-only item
 * would then sit paused until someone pressed play, which a driver shouldn't have to do.
 *
 * A focus-loss pause within [windowMs] of a connection is taken to be Android Auto's, so
 * playback resumes. The pause may come before the connection is reported or after it, since
 * a car gives no order. It resumes once per connection. A viewer who had paused before
 * connecting stays paused: a paused player holds no focus, so there is no loss to see. So
 * does a pause for any other reason, a focus loss outside the window, and a second loss
 * after the resume.
 */
internal class CarFocusResume(
    private val windowMs: Long = WINDOW_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private var focusPausedAtMs: Long? = null
    private var connectedAtMs: Long? = null
    private var resumed = false

    /** Feeds a play or pause. Returns whether to play on now. */
    fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int): Boolean {
        val focusPause = !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
        focusPausedAtMs = if (focusPause) clock() else null
        return decide()
    }

    /** Feeds the car's connection state. Returns whether to play on now. */
    fun onConnectionChanged(connected: Boolean): Boolean {
        if (!connected) {
            connectedAtMs = null
            resumed = false
            return false
        }
        connectedAtMs = clock()
        return decide()
    }

    private fun decide(): Boolean {
        val resume = !resumed && resumesAfterCarFocus(focusPausedAtMs, connectedAtMs, windowMs)
        if (resume) {
            resumed = true
            focusPausedAtMs = null
        }
        return resume
    }

    internal companion object {
        /** Long enough for a slow head unit, short enough that no viewer's pause is mistaken for it. */
        const val WINDOW_MS: Long = 5_000
    }
}

/**
 * Whether a focus-loss pause at [focusPausedAtMs] was Android Auto connecting at
 * [connectedAtMs]: both happened, within [windowMs] of each other, in either order.
 */
internal fun resumesAfterCarFocus(focusPausedAtMs: Long?, connectedAtMs: Long?, windowMs: Long): Boolean =
    focusPausedAtMs != null && connectedAtMs != null && abs(focusPausedAtMs - connectedAtMs) <= windowMs
