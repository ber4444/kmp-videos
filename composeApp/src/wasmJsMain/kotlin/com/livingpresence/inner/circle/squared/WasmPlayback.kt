package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.ResolvedLadder
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.HTMLVideoElement
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * One stream being played by hls.js in [video], with everything that keeps it going.
 *
 * hls.js tries a failed request again a few times, then reports a fatal error and stops for
 * good. The page used to leave it at that, with a frozen picture. An overloaded server gets
 * there within a minute. So while there is still something to play, hls.js is told to go on
 * loading. Once there isn't, [GiveUpRecovery], as on iOS, waits until the server serves the
 * stream again, resolves the ladder afresh, as the old session tokens may be dead, and loads
 * it into the same video element. Captions listen to that element, so it has to stay.
 */
internal class WasmPlayback(
    private val url: String,
    private val video: HTMLVideoElement,
    private val scope: CoroutineScope,
    private val httpClient: HttpClient,
    private val resolver: LadderResolver,
) {
    private val eventNumber = parseEventNumber(url)
    private val clockStart = TimeSource.Monotonic.markNow()
    private val slowLink = SlowLinkMonitor()
    private val behindLive = BehindLive()
    private val liveEdgeKeeper = LiveEdgeKeeper()
    private val ladderUpgrade = LadderUpgrade()

    /** hls.js itself, or null in a browser that plays the stream without it. */
    var hls: kotlin.js.JsAny? by mutableStateOf(null)
        private set
    var renditions: List<ProbedRendition>? by mutableStateOf(null)
        private set
    var notice: SlowLinkNotice by mutableStateOf(SlowLinkNotice.NONE)
        private set
    var behindLiveSeconds: Double? by mutableStateOf(null)
        private set
    var isLive: Boolean by mutableStateOf(false)
        private set

    /** The viewer wants it to play, although it may be waiting. */
    private var wantsToPlay: Boolean by mutableStateOf(true)

    /** hls.js has reported a fatal error, and no segment has arrived since. */
    private var hasFailed = false
    private var goneOnAtMs = 0L

    /**
     * Answers since the last segment that say something isn't there. hls.js takes a playlist
     * whose session token has died for one that will be back, and asked for it 9 more times,
     * over 21 s, before it reported a fatal error.
     */
    private var refusals = 0

    /** The live edge at the last look. An outage shows as its jump, see [followOutage]. */
    private var lastEdge: Double? = null

    private var ladder: ResolvedLadder? = null

    /** Null while there is no sound without a picture to fall back to. */
    private var soundFallback: SoundOnlyFallback? = null
    private var playsSoundOnly = false
    private var measuring = false
    private var resolving = false
    private var attachedAtMs = 0L
    private var moving = false
    private var lastMovedMs = 0L
    private var lastPosition = 0.0

    private val nowMs: Long get() = clockStart.elapsedNow().inWholeMilliseconds

    // The feed knows an event for a live one before the player has loaded anything.
    private val pulse = LivePulse(
        url = url,
        isLive = { isLive || PublishedFeed.findByStreamUrl(url)?.isLive == true },
        clock = { nowMs },
        fetch = { httpClient.askForPlaylist(it) },
    )

    private val recovery = GiveUpRecovery(
        player = object : GiveUpPlayer {
            override fun hasGivenUp() = (hasFailed && !moving) || videoHasFailed(video)
            override fun wantsToPlay() = wantsToPlay && !hasGivenUp()
            override fun isPlaying() = moving
            override fun isStalled() = wantsToPlay && !moving
            override fun loadProgress() = bytesLoaded(video) + getBufferedAfter(video) + video.currentTime
            override suspend fun reloadAndPlay() = reload()
        },
        askForStream = pulse::ask,
        retryDelays = {
            if (isLive) GiveUpRecovery.LIVE_RETRY_DELAYS else GiveUpRecovery.RECORDING_RETRY_DELAYS
        },
        maxReloads = {
            if (isLive) GiveUpRecovery.LIVE_MAX_RELOADS else GiveUpRecovery.RECORDING_MAX_RELOADS
        },
        spread = { it.spreadOut() },
        graceMs = { if (isLive) GiveUpRecovery.LIVE_GRACE_MS else GiveUpRecovery.RECORDING_GRACE_MS },
    )

    val isPlaying: Boolean get() = wantsToPlay && recovery.state != RecoveryState.STOPPED

    /** Loads the stream and plays it, until [scope] is cancelled. [stop] lets go of hls.js. */
    fun start() {
        listenForPause(
            video,
            onPlay = { if (!wantsToPlay) viewerPlays() },
            // For a pause outside the page's own button: in Picture in Picture, or by a media
            // key. A stream that is loaded afresh or has ended pauses the element as well.
            onPause = {
                val isOurs = hasFailed || video.ended || nowMs - attachedAtMs < SETTLES_WITHIN_MS
                if (wantsToPlay && !isOurs) viewerPauses()
            },
        )
        recovery.viewerPlayed()
        scope.launch { attach(resolve(), startAt = null) }
        scope.launch {
            while (true) {
                look()
                delay(LOOK_EVERY)
            }
        }
    }

    fun stop() {
        hls?.let(::destroyHls)
        hls = null
    }

    fun togglePlay() {
        if (isPlaying) {
            viewerPauses()
            pauseVideo(video)
        } else {
            viewerPlays()
            playVideo(video)
        }
    }

    fun seekTo(seconds: Double) {
        // The end of a live video has nothing after it, and would only stall there.
        val target = liveEdge()?.let { minOf(seconds, it) } ?: seconds
        seekVideo(video, target)
        liveEdgeKeeper.moved(target, liveEdge())
    }

    fun jumpToLive() {
        seekTo(liveEdge() ?: video.duration)
        viewerPlays()
        playVideo(video)
    }

    private fun viewerPlays() {
        wantsToPlay = true
        recovery.viewerPlayed()
    }

    private fun viewerPauses() {
        wantsToPlay = false
        recovery.viewerPaused()
    }

    /** Where hls.js starts a live stream, a few segments before its end. Null if it isn't live. */
    private fun liveEdge(): Double? = hls?.let(::hlsLiveEdge)?.takeIf { it > 0 }

    private suspend fun resolve(): ResolvedLadder? {
        if (eventNumber == null) return null
        resolving = true
        return try {
            withTimeoutOrNull(LADDER_WAIT) { resolver.resolve(eventNumber) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            resolving = false
        }
    }

    private suspend fun reload() {
        val fresh = resolve()
        currentCoroutineContext().ensureActive()
        load(fresh)
    }

    /** Plays [ladder] in place of what there is, from live for who was live, else from here. */
    private fun load(ladder: ResolvedLadder?, keepPosition: Boolean = false) {
        val position = video.currentTime
        val toLive = !keepPosition && liveEdgeKeeper.returnsToLive(position, liveEdge(), paused = !wantsToPlay)
        stop()
        attach(ladder, startAt = position.takeIf { !toLive && it > 0 })
    }

    private fun attach(ladder: ResolvedLadder?, startAt: Double?) {
        // What plays now, not the best that was ever found: see [LadderUpgrade].
        renditions = ladder?.renditions
        this.ladder = ladder
        lastEdge = null
        val sound = ladder?.renditions?.firstOrNull { it.isAudioOnly }
        val lowestVideoTier = ladder?.renditions?.lowestVideoTier
        if (sound == null || lowestVideoTier == null) {
            soundFallback = null
            playsSoundOnly = false
        } else if (soundFallback == null) {
            soundFallback = SoundOnlyFallback(lowestVideoTier.bandwidthBitsPerSecond)
        }
        hasFailed = false
        refusals = 0
        attachedAtMs = nowMs
        val source = sound?.chunklistUri?.takeIf { playsSoundOnly }
            ?: ladder?.let { createBlobUrl(it.masterPlaylistText, "application/vnd.apple.mpegurl") }
            ?: url
        hls = attachHlsWithAbr(
            video,
            source,
            nativeUrl = url,
            startAt = startAt ?: -1.0,
            play = { wantsToPlay },
            onSegment = {
                hasFailed = false
                refusals = 0
            },
            onError = { fatal, status ->
                if (fatal) {
                    hasFailed = true
                    goneOnAtMs = nowMs
                } else if (status in 400..499 && status != 408 && status != 429) {
                    refusals++
                }
            },
        )
    }

    private fun look() {
        val now = nowMs
        val position = video.currentTime
        if (position != lastPosition) lastMovedMs = now
        lastPosition = position
        // The position moves in steps, so one look without a change says nothing.
        moving = !video.paused && now - lastMovedMs < STILL_AFTER_MS && video.readyState >= CAN_PLAY
        if (refusals >= MANY_REFUSALS && !moving) hasFailed = true
        if (hasFailed && moving && now - goneOnAtMs >= GO_ON_EVERY_MS) {
            goneOnAtMs = now
            hls?.let(::goOnLoading)
        }

        val edge = liveEdge()
        hls?.let { isLive = isLive || hlsIsLive(it) }
        followOutage(position, edge)
        liveEdgeKeeper.look(position, edge, moving)
        behindLiveSeconds = behindLive.look(position, edge).takeIf { recovery.state == RecoveryState.IDLE }

        recovery.check(now, scope)
        val sample = PlayerSample(
            nowMs = now,
            wantsToPlay = wantsToPlay,
            isPlaying = moving,
            isStalled = !moving,
            videoFrameRate = 0f, // Not measured, as on Android.
            indicatedBitrate = 0.0,
            bufferedAheadSeconds = getBufferedAfter(video),
        )
        slowLink.update(sample, renditions)
        followSlowLink(sample)
        val soundOnly = SlowLinkNotice.SOUND_ONLY.takeIf { playsSoundOnly && moving }
        notice = recovery.notice ?: soundOnly ?: slowLink.notice

        val mayUpgrade = eventNumber != null && !resolving && recovery.state == RecoveryState.IDLE
        val isFrozen = wantsToPlay && !moving && hls != null
        if (mayUpgrade && ladderUpgrade.look(now, isFrozen, renditions)) scope.launch { upgradeLadder() }
    }

    /**
     * Takes someone who was live back there after an outage that outlasted what was loaded, as
     * Android does ([LiveCatchUp] there) and iOS by loading the stream again. hls.js carries on
     * from where it stopped, which left them behind by the length of the freeze.
     */
    private fun followOutage(position: Double, edge: Double?) {
        val before = lastEdge
        lastEdge = edge
        if (edge == null || before == null || edge - before < OUTAGE_SECONDS) return
        // Judged from the edge before the outage: during it, that stood still.
        if (position < edge - LIVE_THRESHOLD_SECONDS &&
            liveEdgeKeeper.returnsToLive(position, before, paused = !wantsToPlay)
        ) {
            seekTo(edge)
        }
    }

    /** Leaves out the picture while the link can't carry one, by the rules in [SoundOnlyFallback]. */
    private fun followSlowLink(sample: PlayerSample) {
        val fallback = soundFallback ?: return
        val player = hls ?: return
        if (resolving || recovery.state != RecoveryState.IDLE) return
        val measure = fallback.look(
            LinkSample(
                nowMs = sample.nowMs,
                soundOnly = playsSoundOnly,
                wantsToPlay = wantsToPlay,
                isPlaying = moving,
                bufferedAheadMs = (sample.bufferedAheadSeconds * 1000).toLong(),
                estimate = linkEstimate(
                    ofPlayer = hlsLinkBitrate(player).toLong(),
                    segmentBytes = lastSegmentBytes(video).toLong(),
                    tookMs = lastSegmentMs(video).toLong(),
                    soundOnly = playsSoundOnly,
                ),
            ),
        )
        if (fallback.tooSlow != playsSoundOnly) {
            playsSoundOnly = fallback.tooSlow
            // The place, not live, on the way down: the sound's playlist runs behind the video's.
            load(ladder, keepPosition = playsSoundOnly)
        } else if (measure && !measuring) {
            measuring = true
            scope.launch {
                try {
                    // Resolved again, as the tokens of what hasn't been loaded for a while may be dead.
                    val fresh = resolve()
                    val rate = fresh?.renditions?.lowestVideoTier?.let { httpClient.measureLink(it.chunklistUri) } ?: 0.0
                    if (fresh != null && playsSoundOnly) ladder = fresh
                    fallback.linkMeasured(nowMs, rate)
                } finally {
                    measuring = false
                }
            }
        }
    }

    /** Loads a ladder with a lower tier, if the server has one now and playback is still frozen. */
    private suspend fun upgradeLadder() {
        val fresh = resolve()?.takeIf { it.renditions.canStepDown } ?: return
        if (!LadderUpgrade.waitForFreeze { wantsToPlay && !moving }) return
        if (renditions.canStepDown || recovery.state != RecoveryState.IDLE) return
        load(fresh)
    }

    private companion object {
        val LOOK_EVERY = 250.milliseconds
        const val STILL_AFTER_MS = 700L
        const val GO_ON_EVERY_MS = 2_000L
        const val MANY_REFUSALS = 3
        const val SETTLES_WITHIN_MS = 1_000L

        /** The live edge moves in steps of some 4 s, and evenly in between. */
        const val OUTAGE_SECONDS = 10.0

        /** `HTMLMediaElement.HAVE_FUTURE_DATA`. */
        const val CAN_PLAY: Short = 3
    }
}

/**
 * Plays [hlsUrl] with hls.js, or [nativeUrl] where the browser has to do it by itself.
 *
 * hls.js gives up on a playlist after two failures and never tries a request again that got
 * no answer at all (status 0), which is what a server that refuses connections looks like
 * from a page. Both get a few more tries here, as a fatal error costs the whole buffer.
 *
 * It also passes over a tier that failed once until that tier loads again, which it then never
 * does: after an outage of 25 s the picture stayed at 360p on a fast link for as long as the
 * other tiers played. `errorPenaltyExpireMs` ends that, and is 0, for never, by default. And if
 * more than one tier failed before something came in again, it was the server and no tier's
 * fault, so all of them count as good at once: everything there is to load comes in within a
 * second then, and the next 25 s used to play at 360p for it.
 *
 * [startAt] is in seconds, or -1 for where hls.js would start. [play] is asked once the stream
 * is ready, as the viewer may have paused meanwhile. After a fatal error nothing more is loaded.
 * Its status is 0 if no answer came.
 */
@JsFun("""
function attachHlsWithAbr(video, hlsUrl, nativeUrl, startAt, play, onSegment, onError) {
    var start = function() { if (play()) video.play().catch(function(){}); };
    video.__bytes = video.__bytes || 0;
    video.__loading = null;
    if (!(window.Hls && window.Hls.isSupported())) {
        if (!video.canPlayType('application/vnd.apple.mpegurl')) return null;
        video.src = nativeUrl;
        if (startAt >= 0) video.addEventListener('loadedmetadata', function() { video.currentTime = startAt; }, { once: true });
        start();
        return null;
    }
    var retry = function(policy, count, isTimeout, response) {
        var status = response ? response.code : 0;
        return !!policy && count < policy.maxNumRetry && (isTimeout || !status || status === 408 || status === 429 || status >= 500);
    };
    var policy = function(name, tries) {
        var base = window.Hls.DefaultConfig[name].default;
        var more = function(from) {
            return Object.assign({}, from, { maxNumRetry: Math.max(tries, from.maxNumRetry), shouldRetry: retry });
        };
        return { default: Object.assign({}, base, { timeoutRetry: more(base.timeoutRetry), errorRetry: more(base.errorRetry) }) };
    };
    var hls = new window.Hls({
        capLevelToPlayerSize: true,
        startPosition: startAt,
        errorPenaltyExpireMs: 15000,
        manifestLoadPolicy: policy('manifestLoadPolicy', 4),
        playlistLoadPolicy: policy('playlistLoadPolicy', 5),
        fragLoadPolicy: policy('fragLoadPolicy', 6)
    });
    var E = window.Hls.Events;
    var failing = {};
    var works = function() {
        if (Object.keys(failing).length > 1) {
            hls.levels.forEach(function(level) { level.loadError = 0; level.fragmentError = 0; });
        }
        failing = {};
    };
    video.__lastBytes = video.__lastMs = 0;
    hls.on(E.MANIFEST_PARSED, start);
    hls.on(E.FRAG_LOADING, function(e, d) { video.__loading = d.frag; });
    hls.on(E.FRAG_LOADED, function(e, d) {
        var s = d.frag.stats;
        video.__bytes += s.loaded;
        video.__loading = null;
        video.__lastBytes = s.loaded;
        video.__lastMs = s.loading.end - s.loading.start;
        works();
        onSegment();
    });
    hls.on(E.LEVEL_LOADED, works);
    hls.on(E.ERROR, function(e, d) {
        // A failed playlist has its level only in the context, unlike a failed segment.
        var tier = d.frag ? d.frag.level : d.context && d.context.level;
        if (d.type === window.Hls.ErrorTypes.NETWORK_ERROR && tier != null) failing[tier] = true;
        onError(!!d.fatal, (d.response && d.response.code) || 0);
    });
    hls.loadSource(hlsUrl);
    hls.attachMedia(video);
    return hls;
}
""")
private external fun attachHlsWithAbr(
    video: kotlin.js.JsAny,
    hlsUrl: String,
    nativeUrl: String,
    startAt: Double,
    play: () -> Boolean,
    onSegment: () -> Unit,
    onError: (fatal: Boolean, status: Int) -> Unit,
): kotlin.js.JsAny?

/** Makes hls.js load again after a fatal error, with everything it has in its buffer. */
@JsFun("function goOnLoading(hls) { hls.startLoad(); }")
private external fun goOnLoading(hls: kotlin.js.JsAny)

/** The position hls.js counts as live, or 0 for a recording or before anything has loaded. */
@JsFun("""
function hlsLiveEdge(hls) {
    var details = hls.latestLevelDetails;
    return details && details.live ? hls.liveSyncPosition || 0 : 0;
}
""")
private external fun hlsLiveEdge(hls: kotlin.js.JsAny): Double

@JsFun("function hlsIsLive(hls) { var d = hls.latestLevelDetails; return !!(d && d.live); }")
private external fun hlsIsLive(hls: kotlin.js.JsAny): Boolean

/** Bytes of video that have arrived, a segment under way included. Only for telling progress. */
@JsFun("function bytesLoaded(video) { return (video.__bytes || 0) + (video.__loading ? video.__loading.stats.loaded : 0); }")
private external fun bytesLoaded(video: kotlin.js.JsAny): Double

@JsFun("function lastSegmentBytes(video) { return video.__lastBytes || 0; }")
private external fun lastSegmentBytes(video: kotlin.js.JsAny): Double

/** How long the last segment took, the wait for the server's answer included. */
@JsFun("function lastSegmentMs(video) { return video.__lastMs || 0; }")
private external fun lastSegmentMs(video: kotlin.js.JsAny): Double

@JsFun("function videoHasFailed(video) { return !!video.error; }")
private external fun videoHasFailed(video: kotlin.js.JsAny): Boolean

@JsFun("""
function listenForPause(video, onPlay, onPause) {
    video.addEventListener('play', function() { onPlay(); });
    video.addEventListener('pause', function() { onPause(); });
}
""")
private external fun listenForPause(video: kotlin.js.JsAny, onPlay: () -> Unit, onPause: () -> Unit)
