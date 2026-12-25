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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import com.livingpresence.mediakit.EventInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.coroutines.flow.first
import kotlin.math.roundToLong
import kotlin.time.Clock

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
    // The engine owns the player; this screen draws it. See [IosPlaybackEngine].
    val playback = remember(url) { IosPlaybackEngine.open(url) }
    DisposableEffect(playback) {
        playback.attachScreen()
        // However the screen goes, not only by its close button.
        onDispose { IosPlaybackEngine.release(playback) }
    }
    // Something else plays now, started in a car: there is nothing left to show here. Only
    // the screen in front may close. One that is fading out, with the next already open,
    // would close that one instead.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playback.isStopped) {
        if (!playback.isStopped) return@LaunchedEffect
        lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
        onClose()
    }
    val bridge = playback.bridge
    val videoZoom = remember(url) { VideoZoomState() }
    val videoAspectRatio = playback.videoAspectRatio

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

    val renditions = playback.renditions
    val positionMs = playback.positionMs
    val durationMs = playback.durationMs
    val isLive = playback.isLive
    var scrubFraction by remember(url) { mutableStateOf(0f) }
    var isScrubbing by remember(url) { mutableStateOf(false) }
    var showVideoControls by remember(url) { mutableStateOf(true) }

    // The chosen caption language persists across videos and app launches; see
    // rememberCaptionController for why that now outweighs the per-video reset it replaced.
    val captionController = rememberCaptionController(available = captionsAvailable)
    var showStats by remember(url) { mutableStateOf(false) }

        // Live captions read the audio-only `_aac` rendition over HTTP instead of
        // tapping the player: MTAudioProcessingTap does not work for HLS, so a tap
        // on the playing item installs cleanly and then never fires. See
        // [CaptionSegmentFeeder]. Only `/live/event…` streams have that sibling, so
        // a manifest entry pointing anywhere else resolves no ladder and gets no
        // captions — while one that *is* a numbered event captions like any other,
        // which is what the demo feed relies on.
        val captionHttp = remember { createHttpClient() }
        val audioChunklistUrl = remember(renditions) {
            renditions?.audioOnlyUri()
        }
        LaunchedEffect(captionController.enabled, audioChunklistUrl) {
            if (!captionController.enabled || audioChunklistUrl == null) return@LaunchedEffect
            CaptionSegmentFeeder(captionHttp).stream(audioChunklistUrl) { playback.positionMs / 1000.0 }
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
    val pictureKey = remember(playback) {
        pictureKey(url, playback.item.recordingMs, Clock.System.now().toEpochMilliseconds())
    }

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
            pictureKey,
            previewPositionMs,
            url,
            mayDownload = playback.mayCapturePreviews &&
                previewGate.mayDownload(bridge.indicatedBitRate(), renditions),
            onTimeout = { timedOut = true },
        )
        if (timedOut) previewGate.timedOut()
        preview = frame?.let { ScrubPreviewFrame(previewPositionMs, it) }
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
                )
            }
    
            val shownBehindLive = playback.behindLiveSeconds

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
                            isPlaying = playback.isPlaying,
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
                                playback.seekTo(target)
                                isScrubbing = false
                            },
                            onPlayPauseToggle = { if (playback.isPlaying) playback.pause() else playback.play() },
                            onJumpToLive = playback::jumpToLive,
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
                                    // Android does — see [PictureInPicture].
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
                BufferingSpinner(visible = playback.isWaiting && !isScrubbing)
                SlowConnectionNotice(
                    // While playback waits there is no sound either.
                    notice = when {
                        isScrubbing -> SlowLinkNotice.NONE
                        playback.isWaiting && playback.slowLinkNotice == SlowLinkNotice.SOUND_ONLY -> SlowLinkNotice.NONE
                        else -> playback.slowLinkNotice
                    },
                )
            }

            // Above the tap area too, so that VoiceOver finds it. While the controls are up,
            // their Jump to live button says it instead. Picture in Picture shows only the
            // player layer, so nothing here reaches it.
            BehindLiveLabel(
                secondsBehind = shownBehindLive.takeIf { !showVideoControls },
                captionsShown = captionController.enabled,
                onJumpToLive = playback::jumpToLive,
            )
    }
}

@Composable
internal actual fun LiveEventThumbnail(
    event: EventInfo,
    mayCapture: Boolean,
    contentDescription: String?,
    modifier: Modifier,
) {
    val engine = remember { PreviewFrameEngine() }
    // The grid reuses this tile for whatever the list shows under the same number next.
    val pictureKey = remember(event) { event.pictureKey(Clock.System.now().toEpochMilliseconds()) }
    var bitmap by remember(pictureKey) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(pictureKey, event.streamUrl, mayCapture) {
        bitmap = engine.getFrame(
            pictureKey,
            0L,
            event.streamUrl,
            FramePatience.GALLERY_THUMBNAIL,
            mayDownload = mayCapture,
        )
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
