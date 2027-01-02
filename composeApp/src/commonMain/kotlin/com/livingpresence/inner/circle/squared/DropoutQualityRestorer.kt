package com.livingpresence.inner.circle.squared

/** What the player screen should do after a look by [DropoutQualityRestorer]. */
internal enum class RestoreStep {
    NONE,

    /**
     * Load the stream afresh at the same position, once the server has served its ladder. If it
     * doesn't, tell [DropoutQualityRestorer.notReloaded].
     */
    RELOAD,

    /**
     * Time the download of one video segment, and give the rate to
     * [DropoutQualityRestorer.linkMeasured].
     */
    MEASURE_LINK,
}

/**
 * Gets the iOS player back to the tier it had before a short dropout (#182).
 *
 * AVPlayer gives a segment about 2 s to answer. A cut that outlasts that makes it
 * step down a tier, often throw away the better video it had loaded, and then take
 * a minute or so (15 to 107 s in the issue's runs) to load the old tier again, even
 * on a fast link. Repeated cuts walk it down the ladder one tier each. The 2 s
 * limit isn't ours to change: the media playlists are Wowza's.
 *
 * So this watches for that pattern and answers [RestoreStep.RELOAD] when the screen should
 * load the stream afresh at the same position. A fresh item drops AVPlayer's stuck choice, but
 * not its bandwidth estimate: since iOS 13 it picks the starting variant itself, so on
 * a link with little margin over 720p it reopens on a lower tier and climbs from there.
 * In the Simulator that was 720p 6.5 s after an 8 Mbps link came back, and 14 to 19 s
 * after a 3 Mbps one, against more than 45 s without this:
 *
 * 1. **A dropout:** no data arrived for [starvedAfterMs] while playback wanted it.
 *    The tier playing as it began is the one to get back to.
 * 2. **A step down because of it:** within [armWindowMs] of the dropout, AVPlayer
 *    moved to a lower tier. A step down with no dropout before it, as on a link that
 *    is simply slow, is AVPlayer's own call and is left alone.
 * 3. **A link that is fast again:** for [healthyForMs] playback has run without a
 *    stall, and data has come in at [throughputMargin] times the lost tier's rate. That is
 *    the rate while something was downloading. Counted over the clock it is no more than the
 *    tier itself takes once the buffer is full, which it always is at the live edge: an iPad
 *    stayed on 360p for 45 s that way, on a link of 300 Mbps.
 * 4. **An event that goes on:** the live edge has moved since the step down. While it stands
 *    still a fresh item runs dry at once and steps down again, and that reload was then the
 *    last for [reloadSpacingMs].
 *
 * **Down to sound only** (#201). Repeated cuts walk playback down to the audio-only tier,
 * where the third check can't pass. AVPlayer fetches small segments one at a time there,
 * each waiting a round trip, so an 8 Mbps link reads about 0.65 Mbps. So on that tier it
 * asks for a measurement instead: [RestoreStep.MEASURE_LINK], one video segment, timed. It
 * reloads if that came in at [audioTierMargin] times the lowest video tier's rate. The margin
 * is wide because the server understates its rates and one segment is a short sample. It
 * doesn't ask for the lost tier's rate, as any picture beats none and AVPlayer picks the
 * tier. A link that is too slow is measured again after [measureSpacingMs], for as long as
 * playback stays on sound only.
 *
 * It then answers once, and doesn't reload again for [reloadSpacingMs]. A reload costs a
 * short pause while the first segment loads, so it waits for a link that plainly
 * carries the old tier. It also skips a buffer of more than [maxBufferAheadSeconds]
 * ahead, which would be a lot to download twice, except of sound, which is small. It gives
 * up after [giveUpAfterMs] on a video tier, or as soon as AVPlayer climbs back by itself.
 *
 * A reload also throws away what is loaded. On an iPad one began just as the server went down,
 * and in place of 27 s of 160p there was nothing for the whole minute until it was back. So the
 * caller asks for the ladder first, and without it calls [notReloaded]: this tries again after
 * [refusedSpacingMs].
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target, CI's
 * included.
 */
internal class DropoutQualityRestorer(
    private val starvedAfterMs: Long = 2_000,
    private val armWindowMs: Long = 30_000,
    private val healthyForMs: Long = 5_000,
    private val throughputMargin: Double = 1.5,
    private val maxBufferAheadSeconds: Double = 60.0,
    private val giveUpAfterMs: Long = 60_000,
    private val reloadSpacingMs: Long = 30_000,
    private val audioTierMargin: Double = 3.0,
    private val measureSpacingMs: Long = 20_000,
    private val refusedSpacingMs: Long = 10_000,
) {
    private var lastBytes = -1.0
    private var lastProgressMs = 0L

    /** What had been loaded so far, and in how many seconds of downloading. */
    private class Loaded(val atMs: Long, val bytes: Double, val transferSeconds: Double)

    /** [Loaded] as seen at each recent sample: the window its rate is taken over. */
    private val window = ArrayDeque<Loaded>()

    private var lastTier = 0.0
    private var starvedAtMs: Long? = null
    private var tierBeforeDropout: Double? = null

    private var armedTier: Double? = null

    private var armedAtMs = 0L
    private var edgeWhenArmed: Double? = null
    private var healthySinceMs: Long? = null
    private var lastReloadMs: Long? = null
    private var reloadingFor: Double? = null

    private var measuring = false
    private var lastMeasureMs: Long? = null
    private var measuredBitsPerSecond: Double? = null

    /** The rate a video segment came in at after [RestoreStep.MEASURE_LINK], 0 if it didn't. */
    fun linkMeasured(bitsPerSecond: Double) {
        measuring = false
        measuredBitsPerSecond = bitsPerSecond
    }

    /** The server had no ladder to give after [RestoreStep.RELOAD], so the old item plays on. */
    fun notReloaded(nowMs: Long) {
        armedTier = reloadingFor
        armedAtMs = nowMs
        lastReloadMs = nowMs - reloadSpacingMs + refusedSpacingMs
    }

    /**
     * Takes [sample] and [bytesLoaded], the bytes the current item has downloaded so
     * far, and answers what to do now. After [RestoreStep.RELOAD] the caller loads a new
     * item, whose byte count starts again from zero. [lowestVideoTier] is the declared
     * rate of the ladder's lowest tier with a picture, or null while the ladder isn't known.
     * [transferSeconds] is how long those bytes took to download, without the time between
     * downloads, and [liveEdge] the end of a live event in seconds, null for a recording.
     * [highestTier] is the declared rate of the best tier AVPlayer may load now. A step down to
     * that is no loss: see [LargerTierRoom].
     */
    fun update(
        sample: PlayerSample,
        bytesLoaded: Double,
        lowestVideoTier: Double? = null,
        transferSeconds: Double = 0.0,
        liveEdge: Double? = null,
        highestTier: Double = Double.MAX_VALUE,
    ): RestoreStep {
        val now = sample.nowMs
        trackProgress(now, bytesLoaded, transferSeconds)
        // Downloads may stop while paused. That is no dropout, and the first sample after
        // Play mustn't count the pause as time without data.
        if (!sample.wantsToPlay) lastProgressMs = now

        if (sample.wantsToPlay && now - lastProgressMs >= starvedAfterMs) {
            if (starvedAtMs == null) tierBeforeDropout = lastTier.takeIf { it > 0 }
            starvedAtMs = now
        }
        starvedAtMs?.let { if (now - it > armWindowMs) forgetDropout() }

        val tier = sample.indicatedBitrate
        if (tier > 0) {
            if (lastTier > 0 && tier < lastTier && starvedAtMs != null) {
                val target = tierBeforeDropout ?: lastTier
                armedTier = maxOf(armedTier ?: 0.0, target)
                armedAtMs = now
                edgeWhenArmed = liveEdge
            }
            lastTier = tier
        }

        // A measurement counts for the look after it, not for one long after.
        val measured = measuredBitsPerSecond
        measuredBitsPerSecond = null

        val armed = armedTier?.coerceAtMost(highestTier) ?: return RestoreStep.NONE
        val soundOnly = lowestVideoTier != null && tier > 0 && tier < lowestVideoTier
        if (tier >= armed || (!soundOnly && now - armedAtMs > giveUpAfterMs)) {
            disarm()
            return RestoreStep.NONE
        }

        val standsStill = liveEdge != null && liveEdge == edgeWhenArmed
        val healthy = sample.wantsToPlay && sample.isPlaying && !sample.isStalled && !standsStill
        if (!healthy) {
            healthySinceMs = null
            return RestoreStep.NONE
        }
        val since = healthySinceMs ?: now.also { healthySinceMs = it }
        if (now - since < healthyForMs) return RestoreStep.NONE
        if (lastReloadMs?.let { now - it < reloadSpacingMs } == true) return RestoreStep.NONE

        if (soundOnly) {
            if (measured == null || measured < audioTierMargin * lowestVideoTier) return measureLink(now)
        } else {
            if (linkBitsPerSecond() < throughputMargin * armed) return RestoreStep.NONE
            if (sample.bufferedAheadSeconds > maxBufferAheadSeconds) return RestoreStep.NONE
        }

        lastReloadMs = now
        reloadingFor = armed
        disarm()
        forgetDropout()
        // The reload starts a new item: its tier and byte count start afresh.
        lastTier = 0.0
        lastBytes = -1.0
        window.clear()
        return RestoreStep.RELOAD
    }

    private fun measureLink(now: Long): RestoreStep {
        // A cut that comes during it, or a link that is slow: not again at once.
        if (measuring || lastMeasureMs?.let { now - it < measureSpacingMs } == true) return RestoreStep.NONE
        measuring = true
        lastMeasureMs = now
        return RestoreStep.MEASURE_LINK
    }

    private fun trackProgress(now: Long, bytesLoaded: Double, transferSeconds: Double) {
        if (lastBytes < 0 || bytesLoaded < lastBytes) {
            // The first sample, or a new item: nothing to measure against yet.
            window.clear()
            lastProgressMs = now
        } else if (bytesLoaded > lastBytes) {
            lastProgressMs = now
        }
        lastBytes = bytesLoaded
        window.addLast(Loaded(now, bytesLoaded, transferSeconds))
        // Keep one sample at or before the window's start, so the span covers it.
        while (window.size > 2 && now - window[1].atMs >= healthyForMs) window.removeFirst()
    }

    /**
     * How fast the link delivered over the window, or 0 while that is shorter than
     * [healthyForMs]. Never less than what came in over the clock, for a player that doesn't
     * say how long its downloads took.
     */
    fun linkBitsPerSecond(): Double {
        val first = window.firstOrNull() ?: return 0.0
        val last = window.last()
        val spanMs = last.atMs - first.atMs
        if (spanMs < healthyForMs) return 0.0
        val bits = (last.bytes - first.bytes) * 8.0
        val transferring = last.transferSeconds - first.transferSeconds
        val overTheClock = bits * 1000.0 / spanMs
        return if (transferring > 0) maxOf(bits / transferring, overTheClock) else overTheClock
    }

    private fun disarm() {
        armedTier = null
        edgeWhenArmed = null
        healthySinceMs = null
    }

    private fun forgetDropout() {
        starvedAtMs = null
        tierBeforeDropout = null
    }
}
