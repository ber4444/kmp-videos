package com.livingpresence.inner.circle.squared

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What there is to know about the link besides the player: its estimate, and a way to time it. */
internal class LinkGauge(
    /** Bits per second, as [LinkSample.estimate] wants it. */
    val estimate: (soundOnly: Boolean) -> Long,
    /** Times one segment of the media playlist at a URL, as [measureLink] does. */
    val measure: suspend (chunklistUrl: String) -> Double,
)

/**
 * [linkEstimate] from the last segment the player loaded, or from the one that is loading, if that
 * is slower. A 720p segment took 7 s on a link that had just gone slow, and with the finished
 * ones alone to judge by, the picture stood still for all of it.
 *
 * Add it to the player as an [AnalyticsListener], and to its data sources as a [TransferListener].
 */
@UnstableApi
internal class SegmentGauge(private val clock: () -> Long = SystemClock::elapsedRealtime) :
    AnalyticsListener, TransferListener {

    private class Arrived(val bytes: Long, val atMs: Long)

    /** What has come in of each running download. Written on the player's loading threads. */
    private val arrived = ConcurrentHashMap<Uri, Arrived>()
    private var lastBytes = 0L
    private var lastTookMs = 0L
    private var loading: Uri? = null
    private var loadingSinceMs = 0L

    fun estimate(ofPlayer: Long, soundOnly: Boolean): Long {
        val estimate = linkEstimate(ofPlayer, lastBytes, lastTookMs, soundOnly)
        return if (soundOnly) estimate else minOf(estimate, rateSoFar() ?: Long.MAX_VALUE)
    }

    /** Null too once nothing comes in any more: that is no slow link, but a lost one. */
    private fun rateSoFar(): Long? {
        val now = clock()
        val part = loading?.let(arrived::get) ?: return null
        if (now - loadingSinceMs < JUDGED_AFTER_MS || now - part.atMs > JUDGED_AFTER_MS) return null
        return segmentRate(part.bytes, now - loadingSinceMs)
    }

    override fun onLoadStarted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        retryCount: Int,
    ) {
        if (mediaLoadData.dataType != C.DATA_TYPE_MEDIA) return
        loading = loadEventInfo.dataSpec.uri
        loadingSinceMs = clock()
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
    ) {
        if (mediaLoadData.dataType != C.DATA_TYPE_MEDIA) return
        lastBytes = loadEventInfo.bytesLoaded
        lastTookMs = loadEventInfo.loadDurationMs
        if (loading == loadEventInfo.dataSpec.uri) loading = null
    }

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (isNetwork) arrived[dataSpec.uri] = Arrived(0, clock())
    }

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (!isNetwork) return
        arrived.computeIfPresent(dataSpec.uri) { _, soFar -> Arrived(soFar.bytes + bytesTransferred, clock()) }
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (isNetwork) arrived.remove(dataSpec.uri)
    }

    private companion object {
        /** A segment is some 2 s long, so one that takes longer than this isn't keeping up. */
        const val JUDGED_AFTER_MS = 2_000L
    }
}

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
                        estimate = link.estimate(soundOnly),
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
