package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition

/**
 * What the player says over the picture when the connection can't keep up. iOS shows all
 * of it, Android all but [STOPPED].
 *
 * [SOUND_ONLY] is for the ladder's audio-only tier: sound plays, but there is no moving
 * picture. AVPlayer drops to it by itself; on Android `SoundOnlyFallback` does it. [WAITING]
 * is for a stall after playback started, when nothing plays at all. Before it existed, a
 * drop to 250 kbps froze the picture on iOS for up to 12 seconds with no word of why (#165).
 */
internal enum class SlowLinkNotice(val text: String?) {
    NONE(null),
    SOUND_ONLY("Slow connection, sound only"),
    WAITING("Slow connection, waiting for the stream"),

    /**
     * [GiveUpRecovery] is waiting for the connection, or loading the stream again. On
     * Android, `LostLinkPolicy` is waiting for the connection.
     */
    RECONNECTING("Connection lost, reconnecting"),

    /** The server answers that it can't serve the stream now, and the app keeps trying. */
    SERVER_BUSY("The video server is overloaded, trying again"),

    /** The server answers, but the live event's playlist has stopped growing ([LivePulse]). */
    STANDS_STILL("No new video from the event right now. Waiting for more."),

    /** [GiveUpRecovery] has stopped trying. Also for a stream that never loaded. */
    STOPPED("Couldn't load the stream. Press Play to try again."),
}

/**
 * One look at the player: every 250 ms by the iOS player screen, every 500 ms by Android's
 * `PlayerState`.
 *
 * @property wantsToPlay the viewer hasn't paused. On iOS the requested rate is above zero,
 * on Android `playWhenReady` is set, and both stay that way during a stall.
 * @property isPlaying media is advancing: AVPlayer's time control status, or ExoPlayer's
 * `isPlaying`.
 * @property isStalled the player is waiting for data with an item to play.
 * @property videoFrameRate frames drawn per second; 0 while only sound plays. Android
 * doesn't measure it and leaves it at 0.
 * @property indicatedBitrate the declared `BANDWIDTH` of the variant AVPlayer last
 * switched to, or 0 or less while unknown, as it always is on Android.
 * @property bufferedAheadSeconds media loaded past the playhead, in seconds.
 * @property bytesLoaded everything the item has downloaded. Only iOS needs it, and gives it.
 */
internal data class PlayerSample(
    val nowMs: Long,
    val wantsToPlay: Boolean,
    val isPlaying: Boolean,
    val isStalled: Boolean,
    val videoFrameRate: Float,
    val indicatedBitrate: Double,
    val bufferedAheadSeconds: Double,
    val bytesLoaded: Double = 0.0,
)

/**
 * Follows the player through slow links: which [SlowLinkNotice] to show and, on iOS,
 * when to make AVPlayer play from the buffer it already has. Android ignores that answer,
 * since ExoPlayer resumes by itself once it has enough loaded.
 *
 * AVPlayer waits out a stall until it predicts it can play on without another
 * one. After a drop from 3 Mbps to 500 kbps that wait lasted about 10 seconds in
 * the Simulator (#164), and after a drop to 250 kbps up to 12 (#165). When the
 * stall has lasted [resumeAfterMs] and at least [resumeBufferSeconds] of media
 * are loaded past the playhead, [update] answers true, and the screen asks
 * AVPlayer to play immediately. Playing those seconds and then waiting again
 * beats a frozen picture, and AVPlayer goes on switching tiers meanwhile.
 * [resumeSpacingMs] keeps the requests from coming back to back.
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target, CI's
 * included.
 */
internal class SlowLinkMonitor(
    private val noticeDelayMs: Long = 2_000,
    private val resumeAfterMs: Long = 1_500,
    private val resumeBufferSeconds: Double = 3.0,
    private val resumeSpacingMs: Long = 5_000,
    /** Some 3 s of the audio-only tier. */
    private val resumeSoundBytes: Double = 20_000.0,
) {
    /** The notice to show after the last [update]. */
    var notice: SlowLinkNotice = SlowLinkNotice.NONE
        private set

    private var hasPlayed = false
    private var soundOnly = false
    private var stalledSinceMs: Long? = null
    private var bytesAtStall = 0.0
    private var lastResumeMs: Long? = null

    /**
     * Takes [sample], updates [notice], and answers whether the player should
     * resume from its buffer now. [renditions] is the resolved ladder, or null
     * while it isn't known.
     */
    fun update(sample: PlayerSample, renditions: List<ProbedRendition>?): Boolean {
        if (sample.isPlaying) hasPlayed = true

        // Paused, the frame rate is 0 whatever the tier, so keep the last answer.
        // Once set, only a drawn frame clears it: the bitrate is back on a video
        // tier seconds before the picture is.
        if (sample.wantsToPlay) {
            soundOnly = sample.videoFrameRate == 0f &&
                (soundOnly || isAudioOnlyBitrate(sample.indicatedBitrate, renditions))
        }

        // The first load has a spinner of its own, so a stall counts only once
        // something has played.
        val stalled = sample.wantsToPlay && sample.isStalled && hasPlayed
        if (!stalled) {
            stalledSinceMs = null
        } else if (stalledSinceMs == null) {
            stalledSinceMs = sample.nowMs
            bytesAtStall = sample.bytesLoaded
        }
        val stalledForMs = stalledSinceMs?.let { sample.nowMs - it }

        notice = when {
            // Nothing plays during a stall, sound included, so it outranks sound only.
            stalledForMs != null && stalledForMs >= noticeDelayMs -> SlowLinkNotice.WAITING
            soundOnly -> SlowLinkNotice.SOUND_ONLY
            else -> SlowLinkNotice.NONE
        }

        val resume = stalledForMs != null &&
            stalledForMs >= resumeAfterMs &&
            (sample.bufferedAheadSeconds >= resumeBufferSeconds || soundHasCome(sample)) &&
            lastResumeMs.let { it == null || sample.nowMs - it >= resumeSpacingMs }
        if (resume) lastResumeMs = sample.nowMs
        return resume
    }

    /**
     * AVPlayer gives the audio-only tier's media as not loaded, so what has come in since the
     * stall has to tell. Left to itself, it waited 20 s at the live edge with the sound there.
     */
    private fun soundHasCome(sample: PlayerSample) =
        soundOnly && sample.bytesLoaded - bytesAtStall >= resumeSoundBytes
}
