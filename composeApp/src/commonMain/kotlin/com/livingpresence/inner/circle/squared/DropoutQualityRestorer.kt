package com.livingpresence.inner.circle.squared

/** What the player screen should do after a look by [DropoutQualityRestorer]. */
internal enum class RestoreStep {
    NONE,

    /** Load the stream afresh at the same position. */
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
 *    stall, and data has come in at [throughputMargin] times the lost tier's rate.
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
    private val reloadSpacingMs: Long = 60_000,
    private val audioTierMargin: Double = 3.0,
    private val measureSpacingMs: Long = 20_000,
) {
    private var lastBytes = -1.0
    private var lastProgressMs = 0L

    /** Bytes loaded so far, as seen at each recent sample: the throughput window. */
    private val window = ArrayDeque<Pair<Long, Double>>()

    private var lastTier = 0.0
    private var starvedAtMs: Long? = null
    private var tierBeforeDropout: Double? = null

    private var armedTier: Double? = null
    private var armedAtMs = 0L
    private var healthySinceMs: Long? = null
    private var lastReloadMs: Long? = null

    private var measuring = false
    private var lastMeasureMs: Long? = null
    private var measuredBitsPerSecond: Double? = null

    /** The rate a video segment came in at after [RestoreStep.MEASURE_LINK], 0 if it didn't. */
    fun linkMeasured(bitsPerSecond: Double) {
        measuring = false
        measuredBitsPerSecond = bitsPerSecond
    }

    /**
     * Takes [sample] and [bytesLoaded], the bytes the current item has downloaded so
     * far, and answers what to do now. After [RestoreStep.RELOAD] the caller loads a new
     * item, whose byte count starts again from zero. [lowestVideoTier] is the declared
     * rate of the ladder's lowest tier with a picture, or null while the ladder isn't known.
     */
    fun update(sample: PlayerSample, bytesLoaded: Double, lowestVideoTier: Double? = null): RestoreStep {
        val now = sample.nowMs
        trackProgress(now, bytesLoaded)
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
            }
            lastTier = tier
        }

        // A measurement counts for the look after it, not for one long after.
        val measured = measuredBitsPerSecond
        measuredBitsPerSecond = null

        val armed = armedTier ?: return RestoreStep.NONE
        val soundOnly = lowestVideoTier != null && tier > 0 && tier < lowestVideoTier
        if (tier >= armed || (!soundOnly && now - armedAtMs > giveUpAfterMs)) {
            disarm()
            return RestoreStep.NONE
        }

        val healthy = sample.wantsToPlay && sample.isPlaying && !sample.isStalled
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
            if (throughputBitsPerSecond() < throughputMargin * armed) return RestoreStep.NONE
            if (sample.bufferedAheadSeconds > maxBufferAheadSeconds) return RestoreStep.NONE
        }

        lastReloadMs = now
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

    private fun trackProgress(now: Long, bytesLoaded: Double) {
        if (lastBytes < 0 || bytesLoaded < lastBytes) {
            // The first sample, or a new item: nothing to measure against yet.
            window.clear()
            lastProgressMs = now
        } else if (bytesLoaded > lastBytes) {
            lastProgressMs = now
        }
        lastBytes = bytesLoaded
        window.addLast(now to bytesLoaded)
        // Keep one sample at or before the window's start, so the span covers it.
        while (window.size > 2 && now - window[1].first >= healthyForMs) window.removeFirst()
    }

    /** Download rate over the window, or 0 while it is shorter than [healthyForMs]. */
    private fun throughputBitsPerSecond(): Double {
        val first = window.firstOrNull() ?: return 0.0
        val last = window.last()
        val spanMs = last.first - first.first
        if (spanMs < healthyForMs) return 0.0
        return (last.second - first.second) * 8.0 * 1000.0 / spanMs
    }

    private fun disarm() {
        armedTier = null
        healthySinceMs = null
    }

    private fun forgetDropout() {
        starvedAtMs = null
        tierBeforeDropout = null
    }
}
