@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import cnames.supported.AVPlayerBridge
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.cinterop.CValue
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVAssetImageGenerator
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVURLAsset
import platform.AVKit.AVPictureInPictureController
import platform.AVKit.AVPictureInPictureControllerDelegateProtocol
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.darwin.NSObject
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIView
import platform.UIKit.UIImageView
import platform.UIKit.UIImage
import platform.UIKit.UIViewContentMode
import platform.CoreGraphics.CGImageRef
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * iOS actuals (Phase 7): AVPlayer-backed playback with background audio and
 * Picture-in-Picture parity, plus the shared HTTP/password/download seams.
 *
 * The server's own playlist advertises only the 720p rendition, so AVPlayer's
 * ABR has nothing to switch between unless it is handed the synthesized ladder,
 * as Android and web are; see [iosLadderPlaylist]. A finished download is played
 * from its local package instead; see [IOSDownloads].
 *
 * AVPlayer is driven through [AVPlayerBridge] — a tiny Obj-C interop wrapper
 * (see `native/avplayer/cinterop/`). Against the Xcode 26.5 SDK, Kotlin/Native
 * cinterop does not merge AVPlayer's Obj-C category methods (play/pause/rate/
 * seek/time-observation) onto the generated class, so they are unreachable from
 * Kotlin directly. The bridge re-exposes them as members of a plain NSObject.
 */
internal actual fun createHttpClient(): HttpClient = HttpClient(Darwin)

// Compose reports RESUMED once the view has appeared and its scene is in the
// foreground and active.
internal actual val onScreenLifecycleState: Lifecycle.State = Lifecycle.State.RESUMED

// onEventClick / loginBackgroundModifier are shared with web in nonAndroidMain.

@Composable
internal actual fun PlatformPlayerScreen(
    url: String,
    captionsAvailable: Boolean,
    onClose: () -> Unit,
) {
    // One AVPlayer (via the Obj-C bridge) per screen. `remember` keeps it across
    // recompositions; the DisposableEffect below releases it on exit.
    // A downloaded stream plays from its package, so it works offline. Online it
    // trades the ladder for the downloaded rendition, the trade the viewer
    // made by downloading it.
    val localFile = remember(url) { IOSDownloads.localFileFor(url) }
    val nsUrl = remember(url) {
        localFile ?: NSURL.URLWithString(url) ?: NSURL.URLWithString("")!!
    }
    // A numbered event streamed from the network plays the synthesized ladder,
    // so its player starts empty until the ladder is resolved (see below).
    val streamsLadder = remember(url) { localFile == null && parseEventNumber(url) != null }
    val liveEdgeKeeper = remember(url) { LiveEdgeKeeper() }
    val bridge = remember(url) {
        configureBackgroundAudio()
        val bridge = if (streamsLadder) AVPlayerBridge() else AVPlayerBridge(uRL = nsUrl)
        bridge.setReloadsAtLiveEdge { position, liveEdge, paused ->
            liveEdgeKeeper.returnsToLive(position, liveEdge.takeUnless { it.isNaN() }, paused)
        }
        bridge
    }
    val playerLayer = remember(bridge) { bridge.playerLayer!! }
    val videoZoom = remember(url) { VideoZoomState() }
    var videoAspectRatio by remember(url) { mutableFloatStateOf(16f / 9f) }

    LaunchedEffect(videoZoom.viewportSize, videoAspectRatio) {
        val viewport = videoZoom.viewportSize
        val width = minOf(viewport.width, viewport.height * videoAspectRatio)
        videoZoom.updateBounds(viewport, Size(width, width / videoAspectRatio))
    }
    LaunchedEffect(bridge, videoZoom) {
        // Native views need a native transform; a Compose graphicsLayer does
        // not reliably transform a UIKit interop view. Normalize for UIKit points.
        snapshotFlow {
            Triple(
                videoZoom.scale,
                videoZoom.offset.x / videoZoom.viewportSize.width.coerceAtLeast(1f),
                videoZoom.offset.y / videoZoom.viewportSize.height.coerceAtLeast(1f),
            )
        }.collect { (scale, x, y) ->
            bridge.setVideoZoomScale(scale, offsetX = x, offsetY = y)
        }
    }

    var isWaiting by remember(url) { mutableStateOf(true) }
    var isPlaying by remember(url) { mutableStateOf(false) }
    // Slow links: what to say over the picture, and when to play from the buffer.
    val slowLink = remember(url) { SlowLinkMonitor() }
    // Short dropouts: AVPlayer steps down a tier and is slow to climb back (#182).
    val qualityRestorer = remember(url) { DropoutQualityRestorer() }
    val clockStart = remember(url) { TimeSource.Monotonic.markNow() }
    var slowLinkNotice by remember(url) { mutableStateOf(SlowLinkNotice.NONE) }
    var renditions by remember(url) { mutableStateOf<List<com.livingpresence.mediakit.ProbedRendition>?>(null) }
    // Longer dropouts: AVPlayer gives up, and the stream has to be loaded again.
    val recovery = remember(bridge) {
        val player = BridgeGiveUpPlayer(bridge) {
            // An event opened without a connection has found no ladder, and would play
            // on as plain 720p, with no lower tier for a slow link and no captions.
            val found = renditions ?: withTimeoutOrNull(LADDER_WAIT) { resolveRenditions(url) }
            renditions = found
            found?.let { iosLadderPlaylist(it) }
        }
        GiveUpRecovery(player, askForStream = { askForFreshStream(url) })
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { recovery.viewerReturned() }
    var positionMs by remember(url) { mutableStateOf(0L) }
    var durationMs by remember(url) { mutableStateOf(0L) }
    // A recording has no length either until it has loaded, so that alone isn't live (#212).
    val liveLabel = remember(url) { LiveLabel() }
    var isLive by remember(url) { mutableStateOf(false) }
    // How far behind live to tell the viewer: AVPlayer gives a live stream no duration, so
    // there is no slider, and this is the only way back to live by hand (#206).
    val behindLive = remember(url) { BehindLive() }
    var behindLiveSeconds by remember(url) { mutableStateOf<Double?>(null) }
    var scrubFraction by remember(url) { mutableStateOf(0f) }
    var isScrubbing by remember(url) { mutableStateOf(false) }
    var showVideoControls by remember(url) { mutableStateOf(true) }

    // The chosen caption language persists across videos and app launches; see
    // rememberCaptionController for why that now outweighs the per-video reset it replaced.
    val captionController = rememberCaptionController(available = captionsAvailable)
    var showStats by remember(url) { mutableStateOf(false) }

        LaunchedEffect(url) {
            val ladder = async { resolveRenditions(url) }
            if (streamsLadder) {
                // Playback waits for the ladder, but not for long: a slow probe
                // starts the plain 720p stream instead, and the ladder still
                // arrives below for captions.
                val playlist = withTimeoutOrNull(LADDER_WAIT) { ladder.await() }
                    ?.let { iosLadderPlaylist(it) }
                if (playlist != null) bridge.loadMultivariantPlaylist(playlist) else bridge.loadURL(nsUrl)
                bridge.play()
            }
            // Null, offline, must not undo what the recovery has found meanwhile.
            ladder.await()?.let { renditions = it }
        }
    
        // Live captions read the audio-only `_aac` rendition over HTTP instead of
        // tapping the player: MTAudioProcessingTap does not work for HLS, so a tap
        // on the playing item installs cleanly and then never fires. See
        // [CaptionSegmentFeeder]. Only `/live/event…` streams have that sibling, so
        // a manifest entry pointing anywhere else resolves no ladder and gets no
        // captions — while one that *is* a numbered event captions like any other,
        // which is what the demo feed relies on.
        val captionHttp = remember { createHttpClient() }
        val audioChunklistUrl = remember(renditions) {
            renditions?.firstOrNull { it.isAudioOnly }?.chunklistUri
        }
        LaunchedEffect(captionController.enabled, audioChunklistUrl) {
            if (!captionController.enabled || audioChunklistUrl == null) return@LaunchedEffect
            CaptionSegmentFeeder(captionHttp).stream(audioChunklistUrl) { positionMs / 1000.0 }
        }

        // What the player is doing is polled on a wall-clock timer, not read in the
        // time observer below: AVPlayer calls that observer as playback time advances,
        // so it goes quiet for exactly as long as playback is frozen. That includes the
        // play/pause button, which would otherwise stay on "Pause" after pausing during
        // a freeze, with no way to resume.
        LaunchedEffect(bridge) {
            while (true) {
                bridge.settleReload()
                liveEdgeKeeper.look(
                    position = CMTimeGetSeconds(bridge.currentTime()),
                    liveEdge = bridge.liveEdge().takeUnless { it.isNaN() },
                    playing = bridge.isPlaybackActive(),
                )
                val nowMs = clockStart.elapsedNow().inWholeMilliseconds
                if (localFile == null) {
                    recovery.check(nowMs, scope = this)
                } else if (bridge.hasGivenUp() && bridge.rate() > 0f) {
                    // A download plays from this device, so there is no connection to wait
                    // for. Play pressed outside this screen only has to load it again.
                    bridge.play()
                }
                // The time observer below is quiet during a freeze, when the viewer can
                // still move the slider. While a seek runs, AVPlayer can still report the
                // time it left, and the slider would jump back there (#183): the release
                // already put positionMs at the target.
                val seconds = CMTimeGetSeconds(bridge.currentTime())
                if (seconds.isFinite() && !bridge.isSeeking()) positionMs = (seconds * 1000.0).roundToLong()
                // Not mid-seek, for the same reason: the label would count from the old place.
                if (!bridge.isSeeking()) {
                    behindLiveSeconds = behindLive.look(seconds, bridge.liveEdge().takeUnless { it.isNaN() })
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
                // Only a streamed ladder has a higher tier to go back to, and only while
                // nothing else is reloading the item.
                val mayRestoreQuality = streamsLadder &&
                    recovery.state == RecoveryState.IDLE &&
                    !bridge.isAudioOnly()
                val videoTiers = renditions.orEmpty().filter { !it.isAudioOnly }.sortedBy { it.bandwidthBitsPerSecond }
                val restoreStep = if (mayRestoreQuality) {
                    qualityRestorer.update(
                        sample,
                        bridge.bytesTransferred(),
                        lowestVideoTier = videoTiers.firstOrNull()?.bandwidthBitsPerSecond?.toDouble(),
                    )
                } else {
                    RestoreStep.NONE
                }
                when (restoreStep) {
                    RestoreStep.NONE -> Unit
                    RestoreStep.RELOAD -> {
                        println("player: the link is fast again after a dropout; reloading for the tier it had")
                        bridge.reloadWithLadder(null)
                    }
                    // Next to the player, on a client of its own: a connection from before the
                    // dropout may be dead. The second tier's segments are big enough to time.
                    RestoreStep.MEASURE_LINK -> launch {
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
                val notice = when (recovery.state) {
                    RecoveryState.IDLE -> slowLink.notice
                    RecoveryState.RECONNECTING -> SlowLinkNotice.RECONNECTING
                    RecoveryState.STOPPED -> SlowLinkNotice.STOPPED
                }
                if (notice != slowLinkNotice) {
                    println("player: slow link notice ${slowLinkNotice.name} -> ${notice.name}")
                    slowLinkNotice = notice
                }
                delay(PLAYER_POLL)
            }
        }

        DisposableEffect(url) {
            bridge.play()

            // ~4 Hz position + status pump. `queue = null` → main run loop, safe to
            // touch Compose state directly from the block.
            val observer = bridge.addPeriodicTimeObserverForInterval(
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
    
            onDispose {
                bridge.removeTimeObserver(observer)
                bridge.replaceCurrentItemWithItem(null)
            }
        }
    
    // Keep the slider thumb tracking playback while not being dragged — shared with
    // Android/web via [playbackTrackingFraction]. AVPlayer's live HLS window grows
    // (duration keeps increasing), so a fraction set once would drift from the true
    // position; recomputing keeps the thumb pinned near the live edge.
    LaunchedEffect(positionMs, durationMs, isScrubbing) {
        playbackTrackingFraction(positionMs, durationMs, isScrubbing)?.let { scrubFraction = it }
    }

    val engine = remember { PreviewFrameEngine() }
    val previewGate = remember(url) { ScrubPreviewGate() }
    // The frame and the position it was captured at, kept together: a frame shows only
    // under its own time (#184).
    var preview by remember(url) { mutableStateOf<ScrubPreviewFrame?>(null) }
    val eventNumber = remember(url) { parseEventNumber(url) }
    
    val scrubTargetPositionMs = if (isScrubbing && durationMs > 0L) {
        (durationMs * scrubFraction).roundToLong().coerceIn(0L, durationMs)
    } else 0L
    // Quantized to 2 s for better cache hits. The frame for this position is the
    // only one the bubble may show; until it arrives the bubble is blank, as it is
    // at the start of a drag, never the previous spot's picture under the new time.
    val previewPositionMs = scrubPreviewPosition(scrubTargetPositionMs)
    val previewBitmap = preview?.takeIf { it.positionMs == previewPositionMs }?.bitmap
    
    LaunchedEffect(isScrubbing, previewPositionMs) {
        if (!isScrubbing || durationMs <= 0L || eventNumber == null) {
            if (!isScrubbing) previewGate.dragEnded()
            preview = null
            return@LaunchedEffect
        }
        // The played URL, not the configured default: a concert or review
        // account is issued no host, so only this URL says where `_160p` lives.
        var timedOut = false
        val frame = engine.getFrame(
            eventNumber,
            previewPositionMs,
            url,
            mayDownload = previewGate.mayDownload(bridge.indicatedBitRate(), renditions),
            onTimeout = { timedOut = true },
        )
        if (timedOut) previewGate.timedOut()
        preview = frame?.let { ScrubPreviewFrame(previewPositionMs, it) }
    }
    
        val pipController = rememberPipController(playerLayer)

        // While the app can't be seen, download only the sound (#179), as Android does
        // (see BackgroundAudioPolicy there): AVPlayer goes on loading a video tier for
        // nobody, so the item is swapped to the `_aac` chunklist, and back to the ladder
        // on return. The swap waits [BACKGROUND_AUDIO_GRACE], so a quick trip out and
        // back doesn't rebuffer twice, and never happens while Picture in Picture shows
        // the video. Both swaps resolve the ladder again first: the synthesized playlist
        // pins Wowza's per-session chunklist tokens, which may have gone stale meanwhile.
        // Downloads play from the phone, and a stream with no ladder has no audio tier.
        var inBackground by remember(url) { mutableStateOf(false) }
        DisposableEffect(url) {
            val center = NSNotificationCenter.defaultCenter
            val leaving = center.addObserverForName(
                name = UIApplicationDidEnterBackgroundNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ -> inBackground = true }
            val returning = center.addObserverForName(
                name = UIApplicationWillEnterForegroundNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ -> inBackground = false }
            onDispose {
                center.removeObserver(leaving)
                center.removeObserver(returning)
            }
        }
        LaunchedEffect(bridge, streamsLadder) {
            if (!streamsLadder) return@LaunchedEffect
            snapshotFlow { inBackground }.collectLatest { hidden ->
                if (hidden) {
                    delay(BACKGROUND_AUDIO_GRACE)
                    // Picture in Picture counts as seen. Closing its window leaves the app
                    // in the background, so look again until then.
                    while (pipController?.isPictureInPictureActive() == true) delay(1.seconds)
                    if (bridge.isAudioOnly()) return@collectLatest
                    val audio = resolveRenditions(url)
                        ?.firstOrNull { it.isAudioOnly }?.chunklistUri
                        ?.let { NSURL.URLWithString(it) }
                        ?: return@collectLatest
                    currentCoroutineContext().ensureActive()
                    println("player: in the background; playing the audio-only tier")
                    bridge.enterAudioOnly(audio)
                } else if (bridge.isAudioOnly()) {
                    val fresh = withTimeoutOrNull(LADDER_WAIT) { resolveRenditions(url) }
                    currentCoroutineContext().ensureActive()
                    fresh?.let { renditions = it }
                    println("player: back on screen; playing the ladder")
                    // A failed resolution goes back to the ladder it had. If its tokens
                    // have gone stale, the give-up recovery loads it afresh.
                    bridge.leaveAudioOnlyWithLadder(fresh?.let { iosLadderPlaylist(it) })
                }
            }
        }
    
        Box(
            modifier = Modifier.fillMaxSize()
                .onSizeChanged { videoZoom.updateBounds(it.toSize(), videoZoom.contentSize) }
                .videoZoomGestures(videoZoom)
                .background(Color.Black),
        ) {
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                // The native viewport clips the zoomed AVPlayerLayer. Touches
                // stay in Compose for shared pinch gestures and playback controls.
                UIKitView(
                    factory = { bridge.createPlayerView()!! },
                    modifier = Modifier.fillMaxSize(),
                    properties = UIKitInteropProperties(interactionMode = null),
                    onRelease = { bridge.replaceCurrentItemWithItem(null) },
                )
            }
    
            // To the seekable end, where a live stream starts. This used to seek to `durationMs`,
            // which is 0 for a live stream, as AVPlayer gives it no duration: the start of the
            // window (#206). A viewer who seeks to that end stays up to 5.6 s behind it, which
            // [LiveEdgeKeeper] counts as live, and [BehindLive] too. With no edge to go to, the
            // end of whatever length the item has, as before.
            val jumpToLive: () -> Unit = {
                val edge = bridge.liveEdge()
                if (!edge.isNaN()) {
                    bridge.seekToTime(CMTimeMakeWithSeconds(edge, 600))
                    liveEdgeKeeper.moved(edge, edge)
                    positionMs = (edge * 1000.0).roundToLong() // Now, not at the next poll.
                    behindLiveSeconds = null
                } else if (durationMs > 0L) {
                    bridge.seekToTime(CMTimeMakeWithSeconds(durationMs / 1000.0, 600))
                }
                recovery.viewerPlayed()
                bridge.play()
            }
            // While AVPlayer has given up, a seek does nothing, and its notice says what is
            // going on.
            val shownBehindLive = behindLiveSeconds.takeIf { recovery.state == RecoveryState.IDLE }

            // Match Android: tapping the video only shows or hides controls.
            // Playback remains under the dedicated play/pause control.
            val tapSource = remember { MutableInteractionSource() }
            var thumbCenterRootX by remember { mutableStateOf(0f) }
            var controlsBoxRootX by remember { mutableStateOf(0f) }
            var controlsBoxWidthPx by remember { mutableStateOf(0f) }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(interactionSource = tapSource, indication = null) {
                        showVideoControls = !showVideoControls
                    }
            ) {
                AnimatedVisibility(
                    visible = showVideoControls,
                    modifier = Modifier.fillMaxSize(),
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        PlayerControlsOverlay(
                            modifier = Modifier.fillMaxSize().onGloballyPositioned {
                                val bounds = it.boundsInWindow()
                                controlsBoxRootX = bounds.left
                                controlsBoxWidthPx = bounds.width
                            },
                            isPlaying = isPlaying,
                            durationMs = durationMs,
                            positionMs = positionMs,
                            isLive = isLive,
                            isSeekable = durationMs > 0L,
                            isScrubbing = isScrubbing,
                            sliderFraction = scrubFraction,
                            onSliderValueChange = {
                                isScrubbing = true
                                scrubFraction = it
                            },
                            onSliderValueChangeFinished = {
                                val target = (durationMs * scrubFraction)
                                    .toLong()
                                    .coerceIn(0L, durationMs)
                                bridge.seekToTime(CMTimeMakeWithSeconds(target / 1000.0, 600))
                                positionMs = target // Now, not at the next poll.
                                isScrubbing = false
                            },
                            onPlayPauseToggle = {
                                if (isPlaying) {
                                    recovery.viewerPaused()
                                    bridge.pause()
                                } else {
                                    recovery.viewerPlayed()
                                    bridge.play()
                                }
                                isPlaying = !isPlaying // Now, not at the next poll.
                            },
                            onJumpToLive = jumpToLive,
                            onThumbCenterXChanged = { thumbCenterRootX = it },
                            onClose = onClose,
                            captionLanguage = captionController.selected.translateTo,
                            behindLiveSeconds = shownBehindLive,
                            topRightControls = {
                                PlayerTopRightControls(
                                    captionController = captionController,
                                    // The caption overlay is drawn only while the
                                    // controls are down, so switching captions on has
                                    // to take the controls with it or nothing appears.
                                    onCaptionsShown = { showVideoControls = false },
                                    onToggleStats = { showStats = !showStats },
                                    qualityMenu = {
                                        QualityMenu(
                                            renditions = renditions,
                                            onSetAuto = {},
                                            onPinToRendition = {}
                                        )
                                    },
                                    // No PiP button. iOS enters Picture in Picture by
                                    // itself when the user leaves the app, exactly as
                                    // Android does — see rememberPipController.
                                )
                            }
                        )

                        if (isScrubbing && durationMs > 0L) {
                            Box(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                                ScrubPreviewBubble(
                                    bitmap = previewBitmap,
                                    positionLabel = formatPlaybackTime(scrubTargetPositionMs),
                                    thumbCenterRootX = thumbCenterRootX,
                                    boxRootX = controlsBoxRootX,
                                    boxWidthPx = controlsBoxWidthPx,
                                )
                            }
                        }
                    }
                }

                if (showStats) {
                    StatsOverlay(
                        currentHeight = null,
                        bufferedAfterMs = 0L,
                        renditions = renditions,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(top = 56.dp, start = 8.dp),
                    )
                }

                // Captions along the bottom edge, as on Android: they yield the bottom
                // of the frame to the controls rather than fighting them for the space,
                // cross-fading out while those are up and returning at the edge as soon
                // as they hide. The safe-area padding is the one iOS difference —
                // Android hides its system bars in the player, so it has no home
                // indicator to clear.
                AnimatedVisibility(
                    visible = captionController.enabled && !showVideoControls,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    CaptionOverlay(
                        captions = captionController.captions,
                        modifier = Modifier
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                            .padding(bottom = CAPTION_EDGE_INSET_DP.dp),
                    )
                }
            }

            // Above the tap area, which would otherwise hide them from VoiceOver. They
            // take no touches themselves, and make way for the scrub preview.
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BufferingSpinner(visible = isWaiting && !isScrubbing)
                SlowConnectionNotice(
                    // While playback waits there is no sound either.
                    notice = when {
                        isScrubbing -> SlowLinkNotice.NONE
                        isWaiting && slowLinkNotice == SlowLinkNotice.SOUND_ONLY -> SlowLinkNotice.NONE
                        else -> slowLinkNotice
                    },
                )
            }

            // Above the tap area too, so that VoiceOver finds it. While the controls are up,
            // their Jump to live button says it instead. Picture in Picture shows only the
            // player layer, so nothing here reaches it.
            BehindLiveLabel(
                secondsBehind = shownBehindLive.takeIf { !showVideoControls },
                captionsShown = captionController.enabled,
                onJumpToLive = jumpToLive,
            )
    }
}

/**
 * AVPictureInPictureController for the player layer, or null where PiP is not
 * supported.
 *
 * **Automatic, not a button.** `canStartPictureInPictureAutomaticallyFromInline`
 * is what makes iOS behave the way Android already does: leaving the app while a
 * video plays hands it to the system, with nothing to tap. Until it was set, the
 * only way in was a manual "PiP" control in the player overlay — a control that
 * existed to compensate for this flag being unset, so it went when the flag
 * arrived.
 *
 * Background audio (`AVAudioSession(.playback)`, configured in
 * [configureBackgroundAudio]) and an `UIBackgroundModes: audio` Info.plist entry
 * are prerequisites for PiP to engage at all; both are already in place.
 *
 * **Test it on an iPad Simulator, or a device.** The iPad (A16) one, on iOS 26.5, opens
 * the window; the iPhone ones say Picture in Picture isn't supported and get null here.
 * Older iPhone Simulators said it was and then never opened a window, which is why
 * [PipStartFailureLogger] exists rather than leaving a silent no-op.
 */
@Composable
private fun rememberPipController(layer: AVPlayerLayer): AVPictureInPictureController? {
    if (!AVPictureInPictureController.isPictureInPictureSupported()) {
        return null
    }
    // The controller holds its delegate *weakly*, so the logger has to be
    // retained alongside it — remembered on the same key, released together.
    val delegate = remember(layer) { PipStartFailureLogger() }
    val controller = remember(layer, delegate) {
        AVPictureInPictureController(playerLayer = layer).apply {
            canStartPictureInPictureAutomaticallyFromInline = true
            setDelegate(delegate)
        }
    }
    // iOS opens the window by itself on the way out, but doesn't close it on the way
    // back: the viewer returned to an empty player with the concert still in a corner.
    DisposableEffect(controller) {
        val observer = NSNotificationCenter.defaultCenter.addObserverForName(
            name = UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            if (controller.isPictureInPictureActive()) controller.stopPictureInPicture()
        }
        onDispose { NSNotificationCenter.defaultCenter.removeObserver(observer) }
    }
    return controller
}

/**
 * Reports why PiP refused to start.
 *
 * Without a delegate, `startPictureInPicture` and the automatic path both fail
 * silently: no window appears and nothing says why, which is indistinguishable
 * from the feature not being wired up at all. That ambiguity cost a debugging
 * session — the Simulator's unsupported-but-reported-supported behaviour looks
 * exactly like a real bug — so the failure is now on the console.
 *
 * **A class, not an `object`.** As a singleton this crashed Kotlin/Native's code
 * generator outright — `NativeCodeGeneratorException` in `$init_global()` — while
 * still compiling clean, so the break only appeared when the framework was
 * *linked*. Compiling an iOS change is not evidence that it builds.
 */
private class PipStartFailureLogger : NSObject(), AVPictureInPictureControllerDelegateProtocol {

    override fun pictureInPictureController(
        pictureInPictureController: AVPictureInPictureController,
        failedToStartPictureInPictureWithError: NSError,
    ) {
        println(
            "PiP failed to start: ${failedToStartPictureInPictureWithError.localizedDescription} " +
                "(domain=${failedToStartPictureInPictureWithError.domain}, " +
                "code=${failedToStartPictureInPictureWithError.code})",
        )
    }
}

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
private fun configureBackgroundAudio() {
    AVPlayerBridge.configurePlaybackSession()
}



@Composable
internal actual fun LiveEventThumbnail(
    eventNumber: Int,
    streamUrl: String,
    contentDescription: String?,
    modifier: Modifier,
) {
    val engine = remember { PreviewFrameEngine() }
    var bitmap by remember(eventNumber) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(eventNumber, streamUrl) {
        bitmap = engine.getFrame(eventNumber, 0L, streamUrl, FramePatience.GALLERY_THUMBNAIL)
    }

    if (bitmap != null) {
        androidx.compose.foundation.Image(
            bitmap = bitmap!!,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = ContentScale.Crop
        )
    } else {
        Box(modifier = modifier.background(Color.DarkGray))
    }
}

internal actual val showsAppLinks: Boolean = false

/** A scrub preview frame and the position, in ms, it was captured at. */
private class ScrubPreviewFrame(val positionMs: Long, val bitmap: ImageBitmap)

/** The position the scrub preview captures for [targetMs]: rounded down to 2 s, so nearby drags share a frame. */
private fun scrubPreviewPosition(targetMs: Long): Long = (targetMs / 2000L) * 2000L

/** How long the app stays in the background before playback drops to the audio-only tier, as on Android. */
private val BACKGROUND_AUDIO_GRACE = 5.seconds

/** How often the player screen looks at AVPlayer; see [SlowLinkMonitor] and [GiveUpRecovery]. */
private val PLAYER_POLL = 250.milliseconds

/** The quality tiers of the numbered event at [url]. Null for any other stream, or if none answers. */
private suspend fun resolveRenditions(url: String): List<com.livingpresence.mediakit.ProbedRendition>? {
    val eventNumber = parseEventNumber(url) ?: return null
    // Resolve siblings against the host of the URL being played, not
    // the configured default. An account restricted to a manifest is
    // issued no host, so Default would build an unresolvable URL and
    // silently find no ladder — and therefore no captions.
    val config = com.livingpresence.mediakit.MediaKitConfig.forStreamUrl(url)
        ?: com.livingpresence.mediakit.MediaKitConfig.Default
    return try {
        com.livingpresence.mediakit.LadderResolver(createHttpClient(), config).resolve(eventNumber)?.renditions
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
private suspend fun askForFreshStream(url: String): StreamAnswer {
    val client = HttpClient(Darwin) {
        engine { configureRequest { setCachePolicy(NSURLRequestReloadIgnoringLocalCacheData) } }
    }
    return try {
        client.askForStream(url)
    } finally {
        client.close()
    }
}
