package com.livingpresence.inner.circle.squared

import android.app.Activity
import android.app.Application
import android.net.TrafficStats
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.livingpresence.mediakit.RenditionTier
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Logs what playback downloads, and which rendition it was, from a release build.
 *
 * Off unless the build was made with `-PplaybackMeter=true`: only then does the host call
 * [enable], and [attach] does nothing before that. `tools/meter.sh` reads the log.
 *
 * Every line has the tag [TAG], starts with its kind and goes on in `key=value` pairs:
 * - `rate`, every [SAMPLE_PERIOD]: what the whole app received, and the state it was in.
 *   One sample can mislead. The player fills its buffer in a burst as it starts. Then it
 *   loads a segment at a time, except on a low-RAM phone, where it loads nothing until the
 *   buffer runs low ([MemoryGovernor.adaptiveLoadControl]). There a steady 1 Mbps stream
 *   reads as several Mbps in one sample and zero in the next.
 * - `refill`, as the player starts to load again after such a pause: the bytes the app had
 *   received until then. From one refill to another is a whole number of cycles, so the
 *   bytes between them over the time between them is the real rate. A stream that loads a
 *   segment at a time has no refills, and the mean of its samples is the rate.
 * - `load`, for each media segment: the height of the variant it came from, its bytes and
 *   how much playing time they hold. The height is what tells a 720p load made for its
 *   audio from an audio-only one. An audio-only chunklist names no variant, so its loads
 *   have no height.
 * - `play`, `car` and `decoder`, as each changes, with the elapsed time, to measure the
 *   delay between Android Auto's connection and its audio focus grab.
 * - `stall`, as the picture freezes mid-play and as it moves again ([StallWatch]): `state` is
 *   `start` or `end`, with the elapsed time, the height of the variant playing and `ahead`,
 *   the milliseconds of media loaded past the playhead. An `end` also says why it ended
 *   (`by`) and how long it froze (`frozen`, in ms). These mirror the iOS player's
 *   `player: stalled with Ns buffered ahead` console lines, so the two platforms' frozen
 *   seconds can be read side by side.
 *
 * No line may carry a URI: the stream host and Wowza's session tokens are in it.
 */
@UnstableApi
internal object PlaybackMeter {
    const val TAG: String = "ApolloMeter"

    /** How often a `rate` line is logged. `tools/meter.sh` assumes it when it drops samples. */
    val SAMPLE_PERIOD: Duration = 10.seconds

    /** A pause in loading at least this long means the buffer was full. */
    private const val REFILL_GAP_MS: Long = 3_000

    private var enabled = false
    private var startedActivities = 0

    /**
     * Turns the meter on for this process. Called from `Application.onCreate`, before any
     * activity starts, because an activity that had already started would go uncounted and
     * the screen would read as hidden.
     */
    fun enable(application: Application) {
        if (enabled) return
        enabled = true
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    log("screen state=${screenLabel(startedActivities)} at=${SystemClock.elapsedRealtime()}")
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities--
                    log("screen state=${screenLabel(startedActivities)} at=${SystemClock.elapsedRealtime()}")
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    /** Meters [player] until [scope] is cancelled. Call it on the player's thread. */
    fun attach(player: ExoPlayer, scope: CoroutineScope, inCar: StateFlow<Boolean>) {
        if (!enabled) return
        player.addAnalyticsListener(LoadLog { loadedLabel(player, inCar.value) })
        player.addAnalyticsListener(StallLog(player))
        scope.launch {
            inCar.collect { log("car connected=$it at=${SystemClock.elapsedRealtime()}") }
        }
        scope.launch {
            var bytes = TrafficStats.getUidRxBytes(Process.myUid())
            var at = SystemClock.elapsedRealtime()
            while (true) {
                delay(SAMPLE_PERIOD)
                val bytesNow = TrafficStats.getUidRxBytes(Process.myUid())
                val now = SystemClock.elapsedRealtime()
                log(
                    "rate kbps=${receivedKbps(bytes, bytesNow, now - at) ?: "-"}" +
                        " loaded=${loadedLabel(player, inCar.value)}" +
                        " video=${if (player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) "on" else "off"}" +
                        " height=${heightLabel(player.videoFormat)}" +
                        " screen=${screenLabel(startedActivities)}" +
                        " pip=${HostBridge.inPipState.value}" +
                        " car=${inCar.value}" +
                        " playing=${player.isPlaying}",
                )
                bytes = bytesNow
                at = now
            }
        }
    }

    private fun loadedLabel(player: Player, inCar: Boolean): String {
        val now = player.nowPlaying()
        return loadedLabel(now.uri, now.mediaId, inCar)
    }

    private fun log(line: String) {
        Log.i(TAG, line)
    }

    private class LoadLog(private val loaded: () -> String) : AnalyticsListener {
        private var lastLoadAtMs = SystemClock.elapsedRealtime()

        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            retryCount: Int,
        ) {
            if (mediaLoadData.dataType != C.DATA_TYPE_MEDIA) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastLoadAtMs >= REFILL_GAP_MS) {
                log("refill rx=${TrafficStats.getUidRxBytes(Process.myUid())} at=$now")
            }
            lastLoadAtMs = now
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) = onLoad("completed", loadEventInfo, mediaLoadData)

        override fun onLoadCanceled(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) = onLoad("canceled", loadEventInfo, mediaLoadData)

        private fun onLoad(end: String, info: LoadEventInfo, data: MediaLoadData) {
            if (data.dataType != C.DATA_TYPE_MEDIA) return
            lastLoadAtMs = SystemClock.elapsedRealtime()
            val mediaMs = (data.mediaEndTimeMs - data.mediaStartTimeMs)
                .takeIf { data.mediaStartTimeMs != C.TIME_UNSET && data.mediaEndTimeMs != C.TIME_UNSET }
            val bitrate = data.trackFormat?.bitrate?.takeIf { it != Format.NO_VALUE }
            log(
                "load end=$end track=${trackLabel(data.trackType)} height=${heightLabel(data.trackFormat)}" +
                    " bitrate=${bitrate ?: "-"} bytes=${info.bytesLoaded} ms=${mediaMs ?: "-"} loaded=${loaded()}",
            )
        }

        override fun onPlayWhenReadyChanged(
            eventTime: AnalyticsListener.EventTime,
            playWhenReady: Boolean,
            reason: Int,
        ) = log("play ready=$playWhenReady reason=${playReasonLabel(reason)} at=${SystemClock.elapsedRealtime()}")

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) = log("decoder video=$decoderName at=${SystemClock.elapsedRealtime()}")

        override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) =
            log("decoder video=none at=${SystemClock.elapsedRealtime()}")
    }
}

/**
 * Logs a `stall` line as playback freezes mid-play, and another as it moves again.
 *
 * A stall is the player buffering with play-when-ready set after it has played. The wait as
 * an item opens, after a seek, or after the service swaps the ladder for the audio rendition
 * is not one: [StallWatch] counts none until the player plays again.
 */
@UnstableApi
private class StallLog(private val player: ExoPlayer) : AnalyticsListener {
    private val watch = StallWatch()

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        if (isPlaying) watch.playing()
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        when (state) {
            Player.STATE_BUFFERING -> if (player.playWhenReady) start(eventTime)
            Player.STATE_READY -> end(eventTime, by = "playing", restart = false)
            else -> end(eventTime, by = if (state == Player.STATE_ENDED) "ended" else "stopped", restart = true)
        }
    }

    override fun onPlayWhenReadyChanged(
        eventTime: AnalyticsListener.EventTime,
        playWhenReady: Boolean,
        reason: Int,
    ) {
        if (!playWhenReady) {
            end(eventTime, by = "paused", restart = false)
        } else if (player.playbackState == Player.STATE_BUFFERING) {
            // Play pressed again while it still waits: frozen again, if it had played.
            start(eventTime)
        }
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
            end(eventTime, by = "seek", restart = true)
        }
    }

    override fun onMediaItemTransition(
        eventTime: AnalyticsListener.EventTime,
        mediaItem: MediaItem?,
        reason: Int,
    ) = end(eventTime, by = "item", restart = true)

    private fun start(eventTime: AnalyticsListener.EventTime) {
        val now = SystemClock.elapsedRealtime()
        if (watch.buffering(now)) {
            log("stall state=start at=$now height=${heightLabel(player.videoFormat)} ahead=${ahead(eventTime)}")
        }
    }

    private fun end(eventTime: AnalyticsListener.EventTime, by: String, restart: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val frozenMs = watch.ended(now, restart) ?: return
        log(
            "stall state=end at=$now height=${heightLabel(player.videoFormat)} ahead=${ahead(eventTime)}" +
                " by=$by frozen=$frozenMs",
        )
    }

    private fun ahead(eventTime: AnalyticsListener.EventTime): Long = eventTime.totalBufferedDurationMs

    private fun log(line: String) {
        Log.i(PlaybackMeter.TAG, line)
    }
}

/**
 * Tells a stall from the waits that aren't one, and times it. Not thread-safe: call it on the
 * player's thread.
 *
 * The player has to have played before a wait counts, so the wait as an item opens is never
 * a stall, and [ended] with `restart` makes the next wait an opening one again.
 */
internal class StallWatch {
    private var hasPlayed = false
    private var stalledSinceMs: Long? = null

    /** The player is playing. */
    fun playing() {
        hasPlayed = true
    }

    /** The player waits for media with play-when-ready set. True if a stall starts at [nowMs]. */
    fun buffering(nowMs: Long): Boolean {
        if (!hasPlayed || stalledSinceMs != null) return false
        stalledSinceMs = nowMs
        return true
    }

    /**
     * The player stopped waiting at [nowMs]: it plays again, was paused, or moved on. With
     * [restart] (a seek, another item, stopped or ended), what plays next starts over, so its
     * first wait is not a stall. Returns how long the stall that ended lasted, or null if none
     * was under way.
     */
    fun ended(nowMs: Long, restart: Boolean): Long? {
        if (restart) hasPlayed = false
        val since = stalledSinceMs ?: return null
        stalledSinceMs = null
        return (nowMs - since).coerceAtLeast(0)
    }
}

/** Kilobits per second between two byte counts, or null where the platform doesn't count. */
internal fun receivedKbps(fromBytes: Long, toBytes: Long, elapsedMs: Long): Long? {
    val unsupported = TrafficStats.UNSUPPORTED.toLong()
    if (fromBytes == unsupported || toBytes == unsupported) return null
    if (elapsedMs <= 0 || toBytes < fromBytes) return null
    // Bits per millisecond are kilobits per second.
    return (toBytes - fromBytes) * 8 / elapsedMs
}

/**
 * What the player has loaded, from its item's [uri] and [mediaId]:
 * - `ladder`: the synthesized multivariant playlist, which is a `data:` URI.
 * - `audio`: the `_aac` rendition's own playlist, or `car` while the phone is connected to
 *   Android Auto. The two are the same stream, and only the connection tells them apart.
 * - `download`: a row of the car's Downloads tab.
 * - `plain`: any other playlist: a stream with no siblings, a failed lookup, or a download
 *   opened on the phone, which keeps the media ID of its event.
 * - `none`: nothing.
 */
internal fun loadedLabel(uri: String?, mediaId: String?, inCar: Boolean): String = when {
    mediaId != null && CarMediaIds.downloadNumberOf(mediaId) != null -> "download"
    uri == null -> "none"
    uri.startsWith("data:") -> "ladder"
    uri.substringBefore('?').split('/').any { it.endsWith(RenditionTier.AUDIO.urlSuffix) } ->
        if (inCar) "car" else "audio"
    else -> "plain"
}

private fun screenLabel(startedActivities: Int): String = if (startedActivities > 0) "seen" else "hidden"

private fun heightLabel(format: Format?): String =
    format?.height?.takeIf { it != Format.NO_VALUE }?.toString() ?: "-"

private fun trackLabel(trackType: Int): String = when (trackType) {
    C.TRACK_TYPE_VIDEO -> "video"
    C.TRACK_TYPE_AUDIO -> "audio"
    // What HLS reports for a variant's own segments, muxed or not.
    C.TRACK_TYPE_DEFAULT -> "default"
    else -> trackType.toString()
}

private fun playReasonLabel(reason: Int): String = when (reason) {
    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "user"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "focus_loss"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "noisy"
    Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "ended"
    else -> reason.toString()
}
