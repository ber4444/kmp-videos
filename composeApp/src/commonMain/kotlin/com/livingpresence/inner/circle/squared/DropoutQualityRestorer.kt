package com.livingpresence.inner.circle.squared

/**
 * Gets the iOS player back to the tier it had before a short dropout (#182).
 *
 * AVPlayer gives a segment about 2 s to answer. A cut that outlasts that makes it
 * step down a tier, often throw away the better video it had loaded, and then take
 * a minute or so (15 to 107 s in the issue's runs) to load the old tier again, even
 * on a fast link. Repeated cuts walk it down the ladder one tier each. The 2 s
 * limit isn't ours to change: the media playlists are Wowza's.
 *
 * So this watches for that pattern and answers true when the screen should load the
 * stream afresh at the same position. A fresh item drops AVPlayer's stuck choice, but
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
 *    stall, and the requests in that time downloaded at [throughputMargin] times the
 *    lost tier's rate. That is bytes over the time spent transferring them, not over
 *    the wall clock: on the audio-only tier AVPlayer fetches small segments one at a
 *    time and idles in between, and an 8 Mbps link measured about 0.65 Mbps by the
 *    clock, so after repeated cuts it never qualified and stayed on sound only.
 *
 * It then answers true once, and not again for [reloadSpacingMs]. A reload costs a
 * short pause while the first segment loads, so it waits for a link that plainly
 * carries the old tier. It also skips a buffer of more than [maxBufferAheadSeconds]
 * ahead, which would be a lot to download twice, and it gives up after
 * [giveUpAfterMs], or as soon as AVPlayer climbs back by itself.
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
) {
    private var lastBytes = -1.0
    private var lastProgressMs = 0L

    /** At each recent sample: its time, and the bytes and transfer seconds so far. */
    private val window = ArrayDeque<Triple<Long, Double, Double>>()

    private var lastTier = 0.0
    private var starvedAtMs: Long? = null
    private var tierBeforeDropout: Double? = null

    private var armedTier: Double? = null
    private var armedAtMs = 0L
    private var healthySinceMs: Long? = null
    private var lastReloadMs: Long? = null

    /**
     * Takes [sample], [bytesLoaded], the bytes the current item has downloaded so far,
     * and [transferSeconds], the time its requests spent transferring them, and answers
     * whether to load the stream afresh now. After a true answer the caller loads a new
     * item, whose counts start again from zero.
     */
    fun update(sample: PlayerSample, bytesLoaded: Double, transferSeconds: Double): Boolean {
        val now = sample.nowMs
        trackProgress(now, bytesLoaded, transferSeconds)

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

        val armed = armedTier ?: return false
        if (tier >= armed || now - armedAtMs > giveUpAfterMs) {
            disarm()
            return false
        }

        val healthy = sample.wantsToPlay && sample.isPlaying && !sample.isStalled
        if (!healthy) {
            healthySinceMs = null
            return false
        }
        val since = healthySinceMs ?: now.also { healthySinceMs = it }
        if (now - since < healthyForMs) return false
        if (throughputBitsPerSecond() < throughputMargin * armed) return false
        if (sample.bufferedAheadSeconds > maxBufferAheadSeconds) return false
        if (lastReloadMs?.let { now - it < reloadSpacingMs } == true) return false

        lastReloadMs = now
        disarm()
        forgetDropout()
        // The reload starts a new item: its tier and byte count start afresh.
        lastTier = 0.0
        lastBytes = -1.0
        window.clear()
        return true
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
        window.addLast(Triple(now, bytesLoaded, transferSeconds))
        // Keep one sample at or before the window's start, so the span covers it.
        while (window.size > 2 && now - window[1].first >= healthyForMs) window.removeFirst()
    }

    /**
     * The rate the window's requests downloaded at, while transferring, or 0 while the
     * window is shorter than [healthyForMs] or nothing was transferred in it.
     */
    private fun throughputBitsPerSecond(): Double {
        val first = window.firstOrNull() ?: return 0.0
        val last = window.last()
        if (last.first - first.first < healthyForMs) return 0.0
        val seconds = last.third - first.third
        if (seconds <= 0.0) return 0.0
        return (last.second - first.second) * 8.0 / seconds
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
