package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition

/**
 * One look at the player for [SoundOnlyFallback].
 *
 * @property soundOnly the audio-only rendition is loaded, not the ladder.
 * @property wantsToPlay the viewer hasn't paused.
 * @property bufferedAheadMs media loaded past the playhead.
 * @property estimate what the link carries, in bits per second, see [linkEstimate].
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
 * AVPlayer does this by itself, on the ladder's audio-only tier. ExoPlayer and hls.js drop that
 * tier next to video ones, so the least they can load is 160p. On a
 * 250 kbps link that froze a concert, sound and all, for 2.5 s about every 9 s, for as long
 * as the link stayed slow (measured on a Pixel 7a, #167).
 *
 * **Down to sound:** the buffer has run low, and the player's downloads come in slower than
 * the lowest video tier plays. Both, because each alone is normal: any seek empties the
 * buffer, and a slow link with a full buffer may recover in time. A link that is down
 * altogether is another matter, and the swap needs an answer from the server anyway.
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

internal val List<ProbedRendition>.lowestVideoTier: ProbedRendition?
    get() = filter { !it.isAudioOnly }.minByOrNull { it.bandwidthBitsPerSecond }

/**
 * What the link carries, from the player's own estimate and its last segment. With a picture the
 * lower of the two counts. On sound only it is the higher one: the player's estimate hardly
 * moves with 12 KB segments, so a link that was fast again went unnoticed for a minute, while
 * one of those that comes in at a video tier's rate, wait and all, is a sure sign.
 */
internal fun linkEstimate(ofPlayer: Long, segmentBytes: Long, tookMs: Long, soundOnly: Boolean): Long =
    if (soundOnly) {
        maxOf(ofPlayer, segmentBytes * 8_000 / tookMs.coerceAtLeast(1))
    } else {
        minOf(ofPlayer, segmentRate(segmentBytes, tookMs) ?: Long.MAX_VALUE)
    }

/**
 * The rate a segment of [bytes] came in at, the wait for the server's answer included, or null
 * if it is too small to tell, as those of the audio-only rendition are.
 *
 * The players' own estimates leave that wait out. An overloaded server that took a second to
 * answer each request froze 160p five times in 35 s, on a link that looked good enough.
 */
internal fun segmentRate(bytes: Long, tookMs: Long): Long? =
    if (bytes < 30_000) null else bytes * 8_000 / tookMs.coerceAtLeast(1)
