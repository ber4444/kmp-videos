package com.livingpresence.inner.circle.squared

import android.os.SystemClock
import androidx.media3.common.Player
import com.livingpresence.mediakit.ProbedRendition
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One look at the service player for [SoundOnlyFallback].
 *
 * @property soundOnly the audio-only rendition is loaded, not the ladder.
 * @property wantsToPlay the viewer hasn't paused.
 * @property bufferedAheadMs media loaded past the playhead.
 * @property estimate the player's own bandwidth estimate, in bits per second.
 */
internal data class LinkSample(
    val nowMs: Long,
    val soundOnly: Boolean,
    val wantsToPlay: Boolean,
    val isPlaying: Boolean,
    val bufferedAheadMs: Long,
    val estimate: Long,
)

/**
 * Decides when the link is too slow for any picture, so that at least the sound plays on.
 *
 * AVPlayer does this by itself, on the ladder's audio-only tier. ExoPlayer drops that tier
 * next to video ones (see [BackgroundAudioPolicy]), so the least it can load is 160p. On a
 * 250 kbps link that froze a concert, sound and all, for 2.5 s about every 9 s, for as long
 * as the link stayed slow (measured on a Pixel 7a, #167).
 *
 * **Down to sound:** the buffer has run low, and the player's downloads come in slower than
 * the lowest video tier plays. Both, because each alone is normal: any seek empties the
 * buffer, and a slow link with a full buffer may recover in time. A link that is down
 * altogether is [LostLinkPolicy]'s, and the swap needs an answer from the server anyway.
 *
 * **Back to video:** one video segment, timed ([measureLink]), came in with room to spare.
 * The estimate can't decide it, because the audio's downloads are 12 KB each. It only says
 * how often measuring is worth its data. The bar is higher than on the way down, so a link
 * in between stays where it is. If the picture then lasts less than [relapseMs], the next try
 * waits twice as long.
 *
 * @param lowestVideoTier the declared rate of the ladder's lowest tier with a picture.
 */
internal class SoundOnlyFallback(
    private val lowestVideoTier: Int,
    /** The server understates its rates: 160p is declared at 262 kbps and takes about 356. */
    private val tooSlowBelow: Double = 1.4,
    private val fastEnoughFrom: Double = 1.75,
    private val lowBufferMs: Long = 3_000,
    private val lowForMs: Long = 1_000,
    private val swapTimeoutMs: Long = 10_000,
    private val measureSpacingMs: Long = 20_000,
    private val slowMeasureSpacingMs: Long = 60_000,
    private val firstWaitMs: Long = 20_000,
    private val longestWaitMs: Long = 160_000,
    private val relapseMs: Long = 60_000,
) {
    /** Whether the player should play only the sound. */
    var tooSlow: Boolean = false
        private set

    private var hasPlayed = false
    private var lowSinceMs: Long? = null
    private var askedAtMs = 0L
    private var notBeforeMs = Long.MIN_VALUE
    private var soundSinceMs: Long? = null
    private var videoSinceMs: Long? = null
    private var lastMeasureMs: Long? = null
    private var waitMs = firstWaitMs

    /** Takes [sample], updates [tooSlow], and answers whether to measure the link now. */
    fun look(sample: LinkSample): Boolean {
        if (sample.soundOnly) return lookAtSound(sample)
        soundSinceMs = null
        lookAtVideo(sample)
        return false
    }

    /** The rate a video segment came in at after [look] asked for it, 0 if it didn't. */
    fun linkMeasured(nowMs: Long, bitsPerSecond: Double) {
        lastMeasureMs = nowMs
        if (!tooSlow || bitsPerSecond < fastEnoughFrom * lowestVideoTier) return
        tooSlow = false
        videoSinceMs = nowMs
    }

    /** Something else took the player over, a car for one. The screen starts over after it. */
    fun takenOver() {
        tooSlow = false
        hasPlayed = false
        lowSinceMs = null
        soundSinceMs = null
    }

    private fun lookAtVideo(sample: LinkSample) {
        val now = sample.nowMs
        if (tooSlow) {
            // The sound hasn't come. Either the picture made it after all, or the server
            // doesn't answer, and then it is no use asking again at once.
            val gaveUp = now - askedAtMs >= swapTimeoutMs
            if (gaveUp) notBeforeMs = now + swapTimeoutMs
            if (gaveUp || sample.bufferedAheadMs >= 2 * lowBufferMs) tooSlow = false
            return
        }
        if (sample.isPlaying) hasPlayed = true
        val low = sample.wantsToPlay && hasPlayed && now >= notBeforeMs &&
            sample.bufferedAheadMs < lowBufferMs &&
            sample.estimate < tooSlowBelow * lowestVideoTier
        if (!low) {
            lowSinceMs = null
            return
        }
        val since = lowSinceMs ?: now.also { lowSinceMs = it }
        if (now - since < lowForMs) return
        lowSinceMs = null
        askedAtMs = now
        val relapse = videoSinceMs?.let { now - it < relapseMs } == true
        waitMs = if (relapse) (waitMs * 2).coerceAtMost(longestWaitMs) else firstWaitMs
        tooSlow = true
    }

    private fun lookAtSound(sample: LinkSample): Boolean {
        val now = sample.nowMs
        // The ladder that comes next opens with an empty buffer, which is no sign of anything.
        hasPlayed = false
        lowSinceMs = null
        // Hidden, say, or on the way back to video.
        if (!tooSlow) return false
        val since = soundSinceMs ?: now.also {
            soundSinceMs = it
            lastMeasureMs = null
        }
        if (!sample.wantsToPlay || !sample.isPlaying || now - since < waitMs) return false
        val spacing = if (sample.estimate >= fastEnoughFrom * lowestVideoTier) measureSpacingMs else slowMeasureSpacingMs
        // Counted from the swap too, so a link that still looks slow isn't measured right away.
        return now - (lastMeasureMs ?: (since + waitMs - measureSpacingMs)) >= spacing
    }
}

/** What there is to know about the link besides the player: its estimate, and a way to time it. */
internal class LinkGauge(
    /** Bits per second, from the player's bandwidth meter. */
    val estimate: () -> Long,
    /** Times one segment of the media playlist at a URL, as [measureLink] does. */
    val measure: suspend (chunklistUrl: String) -> Double,
)

/**
 * Whether the screen's event plays only its sound because the link is too slow, for the player
 * screen to say so. Set from the service, as the screen can't tell it from a hidden one.
 */
internal object SlowLinkSound {
    private val state = MutableStateFlow(false)
    val isOnly: StateFlow<Boolean> = state.asStateFlow()

    fun set(soundOnly: Boolean) {
        state.value = soundOnly
    }
}

private val LOOK_PERIOD = 500.milliseconds

internal val List<ProbedRendition>.lowestVideoTier: ProbedRendition?
    get() = filter { !it.isAudioOnly }.minByOrNull { it.bandwidthBitsPerSecond }

/**
 * Feeds [fallback] from [player] and [link], and publishes its answer in [tooSlow], which
 * [swapper] follows. Suspends until cancelled. Call it on the player's thread.
 *
 * Nothing is measured while the screen isn't [seen]: it plays sound only as it is, and
 * is measured again once somebody looks.
 *
 * @param resolve resolves the ladder again. The tokens of a rendition that hasn't been loaded
 *   for a while may be dead, and measuring one of those would read as a slow link for ever.
 */
internal suspend fun SoundOnlyFallback.follow(
    player: Player,
    swapper: BackgroundAudioSwapper,
    seen: StateFlow<Boolean>,
    tooSlow: MutableStateFlow<Boolean>,
    link: LinkGauge,
    resolve: suspend () -> LadderMediaSourceBuilder.ItemResult,
    clock: () -> Long = SystemClock::elapsedRealtime,
) {
    try {
        while (true) {
            delay(LOOK_PERIOD)
            val soundOnly = swapper.playsSoundOnly
            if (soundOnly == null) {
                takenOver()
            } else if (seen.value) {
                val measure = look(
                    LinkSample(
                        nowMs = clock(),
                        soundOnly = soundOnly,
                        wantsToPlay = player.playWhenReady,
                        isPlaying = player.isPlaying,
                        bufferedAheadMs = player.totalBufferedDuration,
                        estimate = link.estimate(),
                    ),
                )
                if (measure) {
                    val rate = resolve().renditions?.lowestVideoTier?.let { link.measure(it.chunklistUri) } ?: 0.0
                    linkMeasured(clock(), rate)
                }
            }
            tooSlow.value = this.tooSlow
            SlowLinkSound.set(this.tooSlow && soundOnly == true)
        }
    } finally {
        SlowLinkSound.set(false)
    }
}
