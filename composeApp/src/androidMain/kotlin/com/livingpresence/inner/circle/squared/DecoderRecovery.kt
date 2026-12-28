package com.livingpresence.inner.circle.squared

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player

private const val TAG = "DecoderRecovery"

/**
 * Decides whether playback that lost its decoder is started again.
 *
 * Android may take a video decoder away from an app that is using it, when it runs short of
 * them, and a decoder may fail by itself. Both happened within 20 s of entering Android XR's
 * Full Space (#199). Media3 tries a decoder again only if the decoder says that it can go on,
 * which one that was taken away never does. The player then fails, although nothing is wrong
 * with the stream or the connection: preparing it again gets a new decoder, and playback
 * carries on where it was.
 *
 * Only [limit] times within [periodMs], though. A stream that can't be decoded fails again at
 * the same place each time, and then the viewer has to be told.
 */
internal class DecoderRecovery(
    private val limit: Int = 3,
    private val periodMs: Long = 60_000L,
) {
    private val recoveredAtMs = ArrayDeque<Long>()

    /** The player failed with [errorCode]. Returns whether to prepare it again now. */
    fun failed(errorCode: Int, nowMs: Long): Boolean {
        if (errorCode !in LOST_DECODER_ERROR_CODES) return false
        while (recoveredAtMs.isNotEmpty() && nowMs - recoveredAtMs.first() >= periodMs) recoveredAtMs.removeFirst()
        if (recoveredAtMs.size >= limit) return false
        recoveredAtMs.addLast(nowMs)
        return true
    }

    private companion object {
        val LOST_DECODER_ERROR_CODES = setOf(
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
    }
}

/**
 * Prepares this player again when it fails for want of a decoder, as [recovery] decides. The
 * item, the position, and play or pause stay as they were.
 *
 * At once, from the error itself: a player that stays failed drops out of the foreground, and
 * since Android 17 it may not start its sound again from the background. For the service's
 * player, so that it holds whatever shows the video. Call it on the player's thread.
 */
internal fun Player.recoverLostDecoder(
    recovery: DecoderRecovery = DecoderRecovery(),
    clock: () -> Long = SystemClock::elapsedRealtime,
) {
    val player = this
    addListener(
        object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (!recovery.failed(error.errorCode, clock())) return
                // Not the exception: its message may name the stream.
                Log.w(TAG, "Lost the decoder (${error.errorCodeName}); preparing the player again.")
                player.prepare()
            }
        },
    )
}
