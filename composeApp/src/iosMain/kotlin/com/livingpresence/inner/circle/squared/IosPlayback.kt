@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cnames.supported.AVPlayerBridge
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.ProbedRendition
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.cinterop.CValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.NSObjectProtocol
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One stream being played, with everything that keeps it going: the ladder, recovery from
 * dropouts, return to live, and the background's audio-only tier. [IosPlaybackEngine] makes
 * and ends it. The player screen only draws it, so none of this depends on composition.
 *
 * Each stream gets an [AVPlayerBridge], and so an AVPlayer, of its own: the bridge remembers
 * unfinished seeks and reloads, which must not reach the next stream.
 *
 * Main thread only. What a screen shows is Compose state.
 *
 * @param scope cancelled by [stop].
 * @param wantsVideo somebody outside the app's own screens shows the video, such as a car.
 * @param onChange called after anything in [state] may have changed.
 */
internal class IosPlayback(
    val item: EngineItem,
    private val scope: CoroutineScope,
    private var wantsVideo: Boolean,
    private val onChange: (IosPlayback) -> Unit,
) : PlayerTransport {
    private val url = item.url

    // A downloaded recording plays from its package, so it works offline. Online it
    // trades the ladder for the downloaded rendition, the trade the viewer
    // made by downloading it.
    val localFile: NSURL? = IOSDownloads.localFileFor(item)
    private val nsUrl = localFile ?: NSURL.URLWithString(url) ?: NSURL.URLWithString("")!!

    // A numbered event streamed from the network plays the synthesized ladder,
    // so its player starts empty until the ladder is resolved (see [loadLadder]).
    private val streamsLadder = localFile == null && parseEventNumber(url) != null
    private val liveEdgeKeeper = LiveEdgeKeeper()

    /**
     * Whether scrub previews may come from the network. Not for a download opened from the
     * offline gallery, which isn't in the feed: by now its address may show another concert.
     */
    val mayCapturePreviews: Boolean = localFile == null || item.eventNumber != null

    val bridge: AVPlayerBridge = run {
        configureBackgroundAudio()
        val bridge = if (streamsLadder) AVPlayerBridge() else AVPlayerBridge(uRL = nsUrl)
        bridge.setReloadsAtLiveEdge { position, liveEdge, paused ->
            liveEdgeKeeper.returnsToLive(position, liveEdge.takeUnless { it.isNaN() }, paused)
        }
        bridge
    }

    var renditions: List<ProbedRendition>? by mutableStateOf(null)
        private set
    var isWaiting: Boolean by mutableStateOf(true)
        private set
    var isPlaying: Boolean by mutableStateOf(false)
        private set
    var positionMs: Long by mutableStateOf(0L)
        private set
    var durationMs: Long by mutableStateOf(0L)
        private set
    var isLive: Boolean by mutableStateOf(false)
        private set
    var videoAspectRatio: Float by mutableFloatStateOf(16f / 9f)
        private set
    var slowLinkNotice: SlowLinkNotice by mutableStateOf(SlowLinkNotice.NONE)
        private set

    /** [IosPlaybackEngine] has ended this for good, for example to play something else. */
    var isStopped: Boolean by mutableStateOf(false)
        private set

    // Slow links: what to say over the picture, and when to play from the buffer.
    private val slowLink = SlowLinkMonitor()

    // Short dropouts: AVPlayer steps down a tier and is slow to climb back (#182).
    private val qualityRestorer = DropoutQualityRestorer()

    // An upright iPhone draws the picture a little smaller than 720p.
    private val largerTierRoom = LargerTierRoom()

    /** The declared rate of the best tier AVPlayer may load, or null while it may load any. */
    private var highestTier: Double? = null
    private val clockStart = TimeSource.Monotonic.markNow()

    // A recording has no length either until it has loaded, so that alone isn't live (#212).
    private val liveLabel = LiveLabel()

    // How far behind live to tell the viewer: AVPlayer gives a live stream no duration, so
    // there is no slider, and this is the only way back to live by hand (#206).
    private val behindLive = BehindLive()
    private var lastBehindLiveSeconds: Double? by mutableStateOf(null)

    /** The ladder AVPlayer has now. Null for the plain stream, also once [renditions] are known. */
    private var playedRenditions: List<ProbedRendition>? = null
    private val ladderUpgrade = LadderUpgrade()

    // The feed knows a live event for one before AVPlayer has loaded anything of it.
    private val mayBeLive: Boolean
        get() = isLive || PublishedFeed.findByStreamUrl(url)?.isLive == true
    private val pulse = LivePulse(
        url = url,
        isLive = { mayBeLive },
        clock = { clockStart.elapsedNow().inWholeMilliseconds },
        fetch = { askForFreshPlaylist(it) },
    )

    // Longer dropouts: AVPlayer gives up, and the stream has to be loaded again.
    private val recovery = GiveUpRecovery(
        BridgeGiveUpPlayer(bridge) {
            // Always resolved afresh: a restarted server doesn't know the old links' session
            // tokens any more, and answers 404 to them for good. An event opened without a
            // connection has no ladder at all yet, and would play on as plain 720p.
            val found = withTimeoutOrNull(LADDER_WAIT) { resolveRenditions(url) } ?: renditions
            renditions = found
            playedRenditions = found
            found?.let { iosLadderPlaylist(it) }
        },
        askForStream = pulse::ask,
        retryDelays = {
            if (mayBeLive) GiveUpRecovery.LIVE_RETRY_DELAYS else GiveUpRecovery.RECORDING_RETRY_DELAYS
        },
        maxReloads = {
            if (mayBeLive) GiveUpRecovery.LIVE_MAX_RELOADS else GiveUpRecovery.RECORDING_MAX_RELOADS
        },
        spread = { it.spreadOut() },
        graceMs = { if (mayBeLive) GiveUpRecovery.LIVE_GRACE_MS else GiveUpRecovery.RECORDING_GRACE_MS },
    )

    /**
     * Null unless the viewer is behind live. Also while AVPlayer has given up: a seek does
     * nothing then, and its notice says what is going on.
     */
    val behindLiveSeconds: Double?
        get() = lastBehindLiveSeconds.takeIf { recovery.state == RecoveryState.IDLE }

    val state: EngineState
        get() = EngineState(
            item = item,
            isPlaying = isPlaying,
            isWaiting = isWaiting,
            positionMs = positionMs,
            durationMs = durationMs,
            isLive = isLive,
            hasStopped = recovery.state == RecoveryState.STOPPED,
        )

    // Whether anybody can see the video: a player screen of the app, unless the app is in
    // the background, or a car.
    private var screens = 0
    private var inBackground = false
    private val seen = MutableStateFlow(wantsVideo)
    private var pictureInPicture: PictureInPicture? = null

    private val timeObserver: Any?
    private val observers: List<NSObjectProtocol>

    init {
        // ~4 Hz position + status pump. `queue = null` → main run loop, safe to
        // touch Compose state directly from the block.
        timeObserver = bridge.addPeriodicTimeObserverForInterval(
            interval = CMTimeMakeWithSeconds(0.25, 600),
            queue = null,
        ) { time: CValue<CMTime> ->
            val seconds = CMTimeGetSeconds(time)
            if (!seconds.isNaN() && !bridge.isSeeking()) positionMs = (seconds * 1000.0).roundToLong()
            bridge.videoSize().useContents {
                if (width > 0.0 && height > 0.0) videoAspectRatio = (width / height).toFloat()
            }
            val durSeconds = CMTimeGetSeconds(bridge.duration())
            if (!durSeconds.isNaN() && durSeconds > 0.0) {
                durationMs = (durSeconds * 1000.0).roundToLong()
            }
        }
        observers = listOf(
            observe(UIApplicationDidEnterBackgroundNotification) {
                inBackground = true
                lookWhoWatches()
            },
            observe(UIApplicationWillEnterForegroundNotification) {
                inBackground = false
                lookWhoWatches()
            },
            observe(UIApplicationDidBecomeActiveNotification) { recovery.viewerReturned() },
        )
    }

    /**
     * Loads the stream and plays it. With [audioOnly], for a car that shows no video, it
     * starts on the audio-only tier rather than downloading video for the first seconds.
     */
    fun start(audioOnly: Boolean) {
        scope.launch { loadLadder(audioOnly) }
        scope.launch { watchPlayer() }
        if (streamsLadder) {
            scope.launch { seen.collectLatest { followViewer(it) } }
        } else if (audioOnly) {
            // No audio tier to play. It keeps a stream with tiers of its own on the lowest.
            bridge.setPreferredPeakBitRate(1.0)
        }
        bridge.play()
    }

    /** A player screen shows this now. */
    fun attachScreen() {
        screens++
        if (pictureInPicture == null) pictureInPicture = bridge.playerLayer?.let { PictureInPicture.create(it) }
        lookWhoWatches()
    }

    /** That screen is gone. True if it was the last one. */
    fun detachScreen(): Boolean {
        screens--
        lookWhoWatches()
        return screens == 0
    }

    fun showVideoOutsideTheApp(wanted: Boolean) {
        wantsVideo = wanted
        lookWhoWatches()
    }

    private fun lookWhoWatches() {
        seen.value = wantsVideo || (screens > 0 && !inBackground)
        if (seen.value && !streamsLadder) bridge.setPreferredPeakBitRate(0.0)
    }

    override fun play() {
        if (isStopped) return
        recovery.viewerPlayed()
        bridge.play()
        isPlaying = true // Now, not at the next look.
        onChange(this)
    }

    /**
     * Every pause has to come through here, also one from the lock screen or a car:
     * [recovery] would otherwise start a stream again that the viewer has paused.
     */
    override fun pause() {
        if (isStopped) return
        recovery.viewerPaused()
        bridge.pause()
        isPlaying = false
        onChange(this)
    }

    override fun seekTo(positionMs: Long) {
        if (isStopped) return
        bridge.seekToTime(CMTimeMakeWithSeconds(positionMs / 1000.0, 600))
        this.positionMs = positionMs // Now, not at the next look.
        onChange(this)
    }

    /**
     * To the seekable end, where a live stream starts. This used to seek to `durationMs`,
     * which is 0 for a live stream, as AVPlayer gives it no duration: the start of the
     * window (#206). A viewer who seeks to that end stays up to 5.6 s behind it, which
     * [LiveEdgeKeeper] counts as live, and [BehindLive] too. With no edge to go to, the
     * end of whatever length the item has, as before.
     */
    fun jumpToLive() {
        val edge = bridge.liveEdge()
        if (!edge.isNaN()) {
            seekTo((edge * 1000.0).roundToLong())
            liveEdgeKeeper.moved(edge, edge)
            lastBehindLiveSeconds = null
        } else if (durationMs > 0L) {
            seekTo(durationMs)
        }
        play()
    }

    /** Ends playback for good and lets go of the player. */
    fun stop() {
        if (isStopped) return
        isStopped = true
        scope.cancel()
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        pictureInPicture?.release()
        pictureInPicture = null
        timeObserver?.let { bridge.removeTimeObserver(it) }
        bridge.pause()
        bridge.replaceCurrentItemWithItem(null)
        isPlaying = false
        isWaiting = false
    }

    private suspend fun loadLadder(audioOnly: Boolean) {
        val ladder = scope.async { resolveRenditions(url) }
        if (streamsLadder) {
            // Playback waits for the ladder, but not for long: a slow probe
            // starts the plain 720p stream instead, and the ladder still
            // arrives below for captions.
            val found = withTimeoutOrNull(LADDER_WAIT) { ladder.await() }
            // Set before anything plays: coming back from the audio needs it.
            found?.let { renditions = it }
            playedRenditions = found
            val playlist = found?.let { iosLadderPlaylist(it) }
            // Only with a ladder to come back to, once somebody can see the video.
            val audio = if (audioOnly && !seen.value && playlist != null) found.audioOnlyUrl() else null
            when {
                audio != null -> bridge.enterAudioOnly(audio)
                playlist != null -> bridge.loadMultivariantPlaylist(playlist)
                else -> bridge.loadURL(nsUrl)
            }
            bridge.play()
        }
        // Null, offline, must not undo what the recovery has found meanwhile.
        ladder.await()?.let { renditions = it }
    }

    /**
     * While the video can't be seen, downloads only the sound (#179), as Android does
     * (see BackgroundAudioPolicy there): AVPlayer goes on loading a video tier for
     * nobody, so the item is swapped to the `_aac` chunklist, and back to the ladder
     * on return. The swap waits [BACKGROUND_AUDIO_GRACE], so a quick trip out and
     * back doesn't rebuffer twice, and never happens while Picture in Picture shows
     * the video. Both swaps resolve the ladder again first: the synthesized playlist
     * pins Wowza's per-session chunklist tokens, which may have gone stale meanwhile.
     * Downloads play from the phone, and a stream with no ladder has no audio tier.
     */
    private suspend fun followViewer(seen: Boolean) {
        if (!seen) {
            delay(BACKGROUND_AUDIO_GRACE)
            // Picture in Picture counts as seen. Closing its window leaves the app
            // in the background, so look again until then.
            while (pictureInPicture?.isActive() == true) delay(1.seconds)
            if (bridge.isAudioOnly()) return
            val audio = resolveRenditions(url)?.audioOnlyUrl() ?: return
            currentCoroutineContext().ensureActive()
            println("player: nobody can see the video; playing the audio-only tier")
            bridge.enterAudioOnly(audio)
        } else if (bridge.isAudioOnly()) {
            val fresh = withTimeoutOrNull(LADDER_WAIT) { resolveRenditions(url) }
            currentCoroutineContext().ensureActive()
            fresh?.let { renditions = it }
            playedRenditions = renditions
            println("player: back on screen; playing the ladder")
            // A failed resolution goes back to the ladder it had. If its tokens have gone
            // stale, the give-up recovery loads it afresh. Playback that started audio only
            // has not loaded a ladder yet, so it is always handed over.
            bridge.leaveAudioOnlyWithLadder(renditions?.let { iosLadderPlaylist(it) })
        }
    }

    // What the player is doing is polled on a wall-clock timer, not read in the
    // time observer above: AVPlayer calls that observer as playback time advances,
    // so it goes quiet for exactly as long as playback is frozen. That includes the
    // play/pause button, which would otherwise stay on "Pause" after pausing during
    // a freeze, with no way to resume.
    private suspend fun watchPlayer() {
        while (true) {
            look()
            onChange(this)
            delay(PLAYER_POLL)
        }
    }

    private fun look() {
        bridge.settleReload()
        liveEdgeKeeper.look(
            position = CMTimeGetSeconds(bridge.currentTime()),
            liveEdge = bridge.liveEdge().takeUnless { it.isNaN() },
            playing = bridge.isPlaybackActive(),
        )
        val nowMs = clockStart.elapsedNow().inWholeMilliseconds
        if (localFile == null) {
            recovery.check(nowMs, scope)
        } else if (bridge.hasGivenUp() && bridge.rate() > 0f) {
            // A download plays from this device, so there is no connection to wait
            // for. Play pressed outside the app only has to load it again.
            bridge.play()
        }
        // The time observer is quiet during a freeze, when the viewer can
        // still move the slider. While a seek runs, AVPlayer can still report the
        // time it left, and the slider would jump back there (#183): the release
        // already put positionMs at the target.
        val seconds = CMTimeGetSeconds(bridge.currentTime())
        if (seconds.isFinite() && !bridge.isSeeking()) positionMs = (seconds * 1000.0).roundToLong()
        // Not mid-seek, for the same reason: the label would count from the old place.
        if (!bridge.isSeeking()) {
            lastBehindLiveSeconds = behindLive.look(seconds, bridge.liveEdge().takeUnless { it.isNaN() })
        }
        // AVPlayer pauses itself when it gives up, but the viewer didn't.
        val recovering = recovery.state == RecoveryState.RECONNECTING
        isWaiting = recovering || bridge.isWaitingToPlay()
        liveLabel.look(
            itemReady = bridge.isReadyToPlay(),
            indefiniteDuration = bridge.hasIndefiniteDuration(),
        )
        isLive = liveLabel.isLive
        isPlaying = recovering || bridge.rate() > 0f

        val sample = PlayerSample(
            nowMs = nowMs,
            wantsToPlay = bridge.rate() > 0f,
            isPlaying = bridge.isPlaybackActive(),
            isStalled = bridge.isStalled(),
            videoFrameRate = bridge.videoFrameRate(),
            indicatedBitrate = bridge.indicatedBitRate(),
            bufferedAheadSeconds = bridge.secondsBufferedAhead(),
            bytesLoaded = bridge.bytesTransferred(),
        )
        // The background's audio-only item plays sound only by design, not for a
        // slow link, and would leave "sound only" up for a moment on return.
        if (!bridge.isAudioOnly() && slowLink.update(sample, renditions)) {
            println(
                "player: stalled with ${sample.bufferedAheadSeconds}s buffered ahead " +
                    "on ${sample.indicatedBitrate.toLong()} bps; playing from the buffer",
            )
            bridge.playImmediately()
        }
        restoreQuality(sample)
        followLinkRoom(nowMs)
        upgradeLadder(sample)
        val notice = recovery.notice ?: slowLink.notice
        if (notice != slowLinkNotice) {
            println("player: slow link notice ${slowLinkNotice.name} -> ${notice.name}")
            slowLinkNotice = notice
        }
    }

    /**
     * Reloads for the tier a dropout has cost, but only with a whole ladder fresh from the server.
     * One that can't serve that now won't serve the new item either, and the reload throws away
     * all that is loaded.
     */
    private suspend fun reloadForQuality() {
        val found = withTimeoutOrNull(LADDER_WAIT) { resolveRenditions(url) }
        if (found == null || found.size < renditions.orEmpty().size) {
            qualityRestorer.notReloaded(clockStart.elapsedNow().inWholeMilliseconds)
            return
        }
        // The viewer may have paused meanwhile, and a reload plays.
        if (!mayRestoreQuality() || bridge.rate() == 0f) return
        println("player: the link is fast again after a dropout; reloading for the tier it had")
        renditions = found
        playedRenditions = found
        bridge.reloadWithLadder(iosLadderPlaylist(found))
    }

    /** Loads a ladder with a lower tier, if playback has frozen without one: see [LadderUpgrade]. */
    private fun upgradeLadder(sample: PlayerSample) {
        fun mayUpgrade() = streamsLadder && recovery.state == RecoveryState.IDLE && !bridge.isAudioOnly()
        if (!mayUpgrade() || !ladderUpgrade.look(sample.nowMs, bridge.isStalled(), playedRenditions)) return
        scope.launch {
            val found = withTimeoutOrNull(LADDER_WAIT) { resolveRenditions(url) }
            if (!found.canStepDown || !LadderUpgrade.waitForFreeze { bridge.isStalled() }) return@launch
            if (playedRenditions.canStepDown || !mayUpgrade()) return@launch
            renditions = found
            playedRenditions = found
            bridge.reloadWithLadder(found?.let { iosLadderPlaylist(it) })
        }
    }

    /** Lets AVPlayer load a tier larger than the picture only while the link has room for it. */
    private fun followLinkRoom(nowMs: Long) {
        if (!mayRestoreQuality()) return
        val height = bridge.heightOfLargerTier().toInt()
        val (larger, smaller) = renditions.orEmpty().filter { !it.isAudioOnly }.partition { it.height >= height }
        val tier = larger.minByOrNull { it.height }.takeIf { height > 0 && smaller.isNotEmpty() }
        val hasRoom = tier == null ||
            largerTierRoom.look(nowMs, qualityRestorer.linkBitsPerSecond(), tier.bandwidthBitsPerSecond)
        bridge.staysWithinPicture = !hasRoom
        highestTier = if (hasRoom) null else smaller.maxOf { it.bandwidthBitsPerSecond }.toDouble()
    }

    // Only a streamed ladder has a higher tier to go back to, and only while
    // nothing else is reloading the item.
    private fun mayRestoreQuality() =
        streamsLadder && recovery.state == RecoveryState.IDLE && !bridge.isAudioOnly()

    private fun restoreQuality(sample: PlayerSample) {
        if (!mayRestoreQuality()) return
        val videoTiers = renditions.orEmpty().filter { !it.isAudioOnly }.sortedBy { it.bandwidthBitsPerSecond }
        val step = qualityRestorer.update(
            sample,
            bridge.bytesTransferred(),
            lowestVideoTier = videoTiers.firstOrNull()?.bandwidthBitsPerSecond?.toDouble(),
            transferSeconds = bridge.transferSeconds(),
            liveEdge = bridge.liveEdge().takeUnless { it.isNaN() },
            highestTier = highestTier ?: Double.MAX_VALUE,
        )
        when (step) {
            RestoreStep.NONE -> Unit
            RestoreStep.RELOAD -> scope.launch { reloadForQuality() }
            // Next to the player, on a client of its own: a connection from before the
            // dropout may be dead. The second tier's segments are big enough to time.
            RestoreStep.MEASURE_LINK -> scope.launch {
                val client = createHttpClient()
                try {
                    val rate = client.measureLink(videoTiers[videoTiers.lastIndex.coerceAtMost(1)].chunklistUri)
                    println("player: sound only after dropouts; the link carries ${rate.toLong()} bps")
                    qualityRestorer.linkMeasured(rate)
                } finally {
                    client.close()
                }
            }
        }
    }
}

private fun observe(name: String?, action: () -> Unit): NSObjectProtocol =
    NSNotificationCenter.defaultCenter.addObserverForName(
        name = name,
        `object` = null,
        queue = NSOperationQueue.mainQueue,
    ) { _ -> action() }

/** The audio-only rendition's own chunklist, or null if the ladder has none. */
internal fun List<ProbedRendition>.audioOnlyUri(): String? = firstOrNull { it.isAudioOnly }?.chunklistUri

private fun List<ProbedRendition>.audioOnlyUrl(): NSURL? = audioOnlyUri()?.let { NSURL.URLWithString(it) }

/**
 * Activates the `.playback` audio session so audio continues when the app is
 * backgrounded. The accompanying `UIBackgroundModes: audio` capability lives in
 * the host Xcode project's Info.plist (not in this Kotlin module).
 *
 * Delegated to [AVPlayerBridge]'s class method for the same category-merge
 * reason as the transport calls: `AVAudioSession.setCategory/setActive` are
 * declared in AVFAudio categories that cinterop does not merge onto the
 * generated class under the Xcode 26.5 SDK.
 */
internal fun configureBackgroundAudio() {
    AVPlayerBridge.configurePlaybackSession()
}

/** How long nobody has to be watching before playback drops to the audio-only tier, as on Android. */
private val BACKGROUND_AUDIO_GRACE = 5.seconds

/** How often [IosPlayback] looks at AVPlayer; see [SlowLinkMonitor] and [GiveUpRecovery]. */
private val PLAYER_POLL = 250.milliseconds

/** The quality tiers of the numbered event at [url]. Null for any other stream, or if none answers. */
private suspend fun resolveRenditions(url: String): List<ProbedRendition>? {
    val eventNumber = parseEventNumber(url) ?: return null
    // Resolve siblings against the host of the URL being played, not
    // the configured default. An account restricted to a manifest is
    // issued no host, so Default would build an unresolvable URL and
    // silently find no ladder — and therefore no captions.
    val config = MediaKitConfig.forStreamUrl(url)
        ?: MediaKitConfig.Default
    return try {
        LadderResolver(createHttpClient(), config).resolve(eventNumber)?.renditions
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

/** AVPlayer, as [GiveUpRecovery] sees it. [ladder] is the playlist to reload, null to load what it had. */
private class BridgeGiveUpPlayer(
    private val bridge: AVPlayerBridge,
    private val ladder: suspend () -> String?,
) : GiveUpPlayer {
    override fun hasGivenUp(): Boolean = bridge.hasGivenUp()
    override fun wantsToPlay(): Boolean = bridge.rate() > 0f
    override fun isPlaying(): Boolean = bridge.isPlaybackActive()
    override fun isStalled(): Boolean = bridge.isStalled()
    override fun loadProgress(): Double = bridge.loadProgress()
    override suspend fun reloadAndPlay() {
        val playlist = ladder()
        // The viewer may have paused meanwhile, and a reload plays.
        currentCoroutineContext().ensureActive()
        println("player: the stream answers again; loading it afresh, gave up: ${bridge.hasGivenUp()}")
        bridge.reloadWithLadder(playlist)
    }
}

/**
 * Asks for [url] over a connection of its own. One left over from before the dropout
 * can stay dead for a long time after the network is back, and a cached copy would
 * answer without any network at all.
 */
private suspend fun askForFreshPlaylist(url: String): PlaylistReply {
    val client = HttpClient(Darwin) {
        engine { configureRequest { setCachePolicy(NSURLRequestReloadIgnoringLocalCacheData) } }
    }
    return try {
        client.askForPlaylist(url)
    } finally {
        client.close()
    }
}
