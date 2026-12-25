package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.HTMLImageElement
import org.w3c.dom.HTMLVideoElement
import kotlinx.browser.document
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@JsFun("""
function createBlobUrl(text, mimeType) {
    const blob = new Blob([text], { type: mimeType });
    return URL.createObjectURL(blob);
}
""")
internal external fun createBlobUrl(text: String, mimeType: String): String

@JsFun("""
function attachHlsWithAbr(videoElement, hlsUrl, nativeUrl) {
    if (window.Hls && window.Hls.isSupported()) {
        var hls = new window.Hls({
            capLevelToPlayerSize: true
        });
        hls.loadSource(hlsUrl);
        hls.attachMedia(videoElement);
        hls.on(window.Hls.Events.MANIFEST_PARSED, function() {
            videoElement.play().catch(function(){});
        });
        return hls;
    } else if (videoElement.canPlayType('application/vnd.apple.mpegurl')) {
        videoElement.src = nativeUrl;
        videoElement.play().catch(function(){});
    }
    return null;
}
""")
internal external fun attachHlsWithAbr(videoElement: kotlin.js.JsAny, hlsUrl: String, nativeUrl: String): kotlin.js.JsAny?

@JsFun("""
function setupVideoListeners(video, onTimeUpdate, onPlay, onPause) {
    video._timeUpdate = function() { onTimeUpdate(video.currentTime, video.duration || 0.0); };
    video._play = function() { onPlay(); };
    video._pause = function() { onPause(); };
    
    video.addEventListener('timeupdate', video._timeUpdate);
    video.addEventListener('play', video._play);
    video.addEventListener('pause', video._pause);
}
""")
internal external fun setupVideoListeners(
    video: kotlin.js.JsAny, 
    onTimeUpdate: (Double, Double) -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit
)

@JsFun("""
function cleanupVideoListeners(video) {
    if(video._timeUpdate) video.removeEventListener('timeupdate', video._timeUpdate);
    if(video._play) video.removeEventListener('play', video._play);
    if(video._pause) video.removeEventListener('pause', video._pause);
}
""")
internal external fun cleanupVideoListeners(video: kotlin.js.JsAny)

@JsFun("function playVideo(video) { video.play().catch(function(){}); }")
internal external fun playVideo(video: kotlin.js.JsAny)

@JsFun("function pauseVideo(video) { video.pause(); }")
internal external fun pauseVideo(video: kotlin.js.JsAny)

@JsFun("function seekVideo(video, time) { video.currentTime = time; }")
internal external fun seekVideo(video: kotlin.js.JsAny, time: Double)

@JsFun("""
function getHlsLevels(hls) {
    if (!hls || !hls.levels) return "[]";
    var levels = hls.levels.map(function(l, i) { 
        return { index: i, height: l.height || 0 }; 
    });
    // Add Auto option
    levels.unshift({ index: -1, height: -1 });
    return JSON.stringify(levels);
}
""")
internal external fun getHlsLevels(hls: kotlin.js.JsAny): String

@JsFun("function setHlsLevel(hls, index) { if(hls) { hls.currentLevel = index; hls.loadLevel = index; } }")
internal external fun setHlsLevel(hls: kotlin.js.JsAny, index: Int)

/**
 * Where hls.js keeps the tier of this [height], or -1 if it has none. Its list isn't the app's
 * ladder: it leaves the audio-only tier out and runs from the lowest quality to the highest.
 */
@JsFun("""
function hlsLevelOfHeight(hls, height) {
    if (!hls || !hls.levels) return -1;
    return hls.levels.findIndex(function(l) { return l.height === height; });
}
""")
internal external fun hlsLevelOfHeight(hls: kotlin.js.JsAny, height: Int): Int

/** The declared rate of the tier hls.js is loading, or 0 while it has none. */
@JsFun("""
function hlsLoadingBitrate(hls) {
    var level = hls.levels && hls.levels[hls.loadLevel];
    return level ? level.bitrate : 0;
}
""")
internal external fun hlsLoadingBitrate(hls: kotlin.js.JsAny): Double

/** How fast hls.js finds the link to be, in bits per second. */
@JsFun("function hlsLinkBitrate(hls) { return hls.bandwidthEstimate; }")
internal external fun hlsLinkBitrate(hls: kotlin.js.JsAny): Double

@JsFun("""
function attachAudioTap(videoElement, onAudioProcess) {
    if (!window.audioContext) {
        window.audioContext = new (window.AudioContext || window.webkitAudioContext)();
    }
    const ctx = window.audioContext;
    const source = ctx.createMediaElementSource(videoElement);
    const processor = ctx.createScriptProcessor(4096, 1, 1);
    
    source.connect(processor);
    processor.connect(ctx.destination);
    source.connect(ctx.destination);
    
    processor.onaudioprocess = function(e) {
        const inputData = e.inputBuffer.getChannelData(0);
        onAudioProcess(inputData, inputData.length, 1, ctx.sampleRate);
    };
    // Keep reference to prevent GC
    videoElement._audioProcessor = processor;
}
""")
internal external fun attachAudioTap(videoElement: kotlin.js.JsAny, onAudioProcess: (kotlin.js.JsAny, Int, Int, Int) -> Unit)

@JsFun("""
function getFloat32ArrayElement(jsFloat32Array, index) {
    return jsFloat32Array[index];
}
""")
internal external fun getFloat32ArrayElement(jsArray: kotlin.js.JsAny, index: Int): Float

@JsFun("function getVideoHeight(video) { return video.videoHeight || 0; }")
internal external fun getVideoHeight(video: kotlin.js.JsAny): Int

@JsFun("""
function getBufferedAfter(video) {
    if (!video.buffered || video.buffered.length === 0) return 0.0;
    var currentTime = video.currentTime;
    for (var i = 0; i < video.buffered.length; i++) {
        var start = video.buffered.start(i);
        var end = video.buffered.end(i);
        if (currentTime >= start && currentTime <= end) {
            return end - currentTime;
        }
    }
    return 0.0;
}
""")
internal external fun getBufferedAfter(video: kotlin.js.JsAny): Double

/** How long the slider has to rest before a preview is downloaded for that spot. */
private val SCRUB_REST = 150.milliseconds

/** How long a preview may take. See [ScrubPreviewGate]. */
private val PREVIEW_LIMIT = 3.seconds

/** A scrub preview, as a data URL, and the second of the video it shows. */
private class WebScrubPreview(val seconds: Int, val dataUrl: String)

@Composable
internal fun WasmPlayerScreen(url: String, captionsAvailable: Boolean, onClose: () -> Unit) {
    val eventNumber = parseEventNumber(url)
    val scope = rememberCoroutineScope()
    val httpClient = remember { HttpClient(Js) }
    // Against the played URL's host rather than the configured default — an
    // account restricted to a manifest is issued no host, and Default would then
    // build an unresolvable URL and silently find no ladder.
    val streamConfig = remember(url) { MediaKitConfig.forStreamUrl(url) ?: MediaKitConfig.Default }
    val ladderResolver = remember(streamConfig) { LadderResolver(httpClient, streamConfig) }
    
    var videoElement by remember { mutableStateOf<HTMLVideoElement?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var currentTime by remember { mutableStateOf(0.0) }
    var duration by remember { mutableStateOf(0.0) }
    var hlsInstance by remember { mutableStateOf<kotlin.js.JsAny?>(null) }
    var showQualityMenu by remember { mutableStateOf(false) }

    var renditions by remember { mutableStateOf<List<com.livingpresence.mediakit.ProbedRendition>?>(null) }
    var showStats by remember { mutableStateOf(false) }
    // The chosen caption language persists across videos and app launches; see
    // rememberCaptionController for why that now outweighs the per-video reset it replaced.
    val captionController = rememberCaptionController(available = captionsAvailable)

    // The Compose surface on web is a single opaque skiko canvas, so (unlike the
    // native players) controls can't be drawn translucently over the HTML <video>.
    // Instead we paint the canvas black and inset the video into the band between
    // the top bar and the bottom controls, measured live so the bars stay tappable.
    val density = LocalDensity.current.density
    var topBarBottomPx by remember { mutableStateOf(0f) }
    var bottomBarTopPx by remember { mutableStateOf(0f) }
    var bottomBarHeightPx by remember { mutableStateOf(0f) }
    // Black strip (CSS px) reserved above the controls for captions when CC is on: the
    // overlay's two caption rows plus its own padding and the gap above the controls.
    val captionStripCss = 72.0
    var captionMenuOpen by remember { mutableStateOf(false) }
    var captionMenuBounds by remember { mutableStateOf<Rect?>(null) }

    // Scrub Preview State
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableStateOf(0f) }
    var preview by remember(url) { mutableStateOf<WebScrubPreview?>(null) }
    val previewGate = remember(url) { ScrubPreviewGate() }
    // From the played URL, like the ladder: a concert is issued no host of its own.
    val previewUrl = remember(url) { siblingRenditionUrl(url, RenditionTier.P160) }
    val pictureKey = remember(url) {
        pictureKey(url, PublishedFeed.findByStreamUrl(url)?.recordingMs, Clock.System.now().toEpochMilliseconds())
    }

    // Keep the slider thumb tracking playback while not being dragged — shared with
    // Android/iOS via [playbackTrackingFraction]. Live HLS duration grows, so a
    // fraction set once would drift from the true position.
    LaunchedEffect(currentTime, duration, isScrubbing) {
        playbackTrackingFraction((currentTime * 1000).toLong(), (duration * 1000).toLong(), isScrubbing)
            ?.let { scrubFraction = it }
    }

    DisposableEffect(Unit) {
        initPreviewEngine()
        onDispose { closePreviewEngine() }
    }

    // The last second has no frame to show at its end, so a drag to the far right stops short of it.
    val previewSeconds = if (isScrubbing) {
        (scrubPreviewPosition(((duration * scrubFraction).coerceAtMost(duration - 1) * 1000).toLong()) / 1000).toInt()
            .coerceAtLeast(0)
    } else 0

    // Every move to another spot restarts this, which gives up the spot before it.
    LaunchedEffect(url, isScrubbing, previewSeconds) {
        preview = null
        if (!isScrubbing) {
            previewGate.dragEnded()
            closePreviewEngine()
            return@LaunchedEffect
        }
        if (previewUrl == null || duration <= 0.0) return@LaunchedEffect
        val saved = savedPreviewFrame(pictureKey, previewSeconds)
        if (saved != null) {
            preview = WebScrubPreview(previewSeconds, saved)
            return@LaunchedEffect
        }
        delay(SCRUB_REST)
        val hls = hlsInstance
        val mayDownload = previewGate.mayDownload(
            indicatedBitrate = hls?.let(::hlsLoadingBitrate) ?: 0.0,
            renditions = renditions,
            linkBitrate = hls?.let(::hlsLinkBitrate) ?: 0.0,
        )
        if (!mayDownload) return@LaunchedEffect
        val frame = withTimeoutOrNull(PREVIEW_LIMIT) { capturePreviewFrame(pictureKey, previewUrl, previewSeconds) }
        if (frame == null) {
            previewGate.timedOut()
            closePreviewEngine()
            return@LaunchedEffect
        }
        preview = WebScrubPreview(previewSeconds, frame)
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {

        DisposableEffect(Unit) {
            document.body?.style?.apply {
                setProperty("background", "black")
            }

            val video = document.createElement("video") as HTMLVideoElement
            video.style.apply {
                // The <video> paints above the Compose canvas (DOM order), so it
                // must be inset to the middle band; top/height are set live from
                // the measured control-bar positions (see LaunchedEffect below).
                setProperty("position", "absolute")
                setProperty("left", "0px")
                setProperty("top", "0px")
                setProperty("width", "100%")
                setProperty("height", "100%")
                setProperty("z-index", "0")
                setProperty("background", "black")
                setProperty("object-fit", "contain")
            }
            video.playsInline = true
            document.body?.appendChild(video)
            videoElement = video
            
            setupVideoListeners(video,
                onTimeUpdate = { time, dur -> currentTime = time; duration = dur },
                onPlay = { isPlaying = true },
                onPause = { isPlaying = false }
            )
            
            attachAudioTap(video) { pcmData, numFrames, channels, sampleRate ->
                val floatArray = FloatArray(numFrames) { i -> getFloat32ArrayElement(pcmData, i) }
                CaptionAudioRouter.get().onPcm(floatArray, numFrames, channels, sampleRate)
            }
            
            onDispose {
                cleanupVideoListeners(video)
                video.remove()
            }
        }

        // Inset the <video> to the band between the top bar and bottom controls so
        // the Compose controls (which render above the black canvas, not over the
        // video) stay visible and tappable. Captions can't overlay the opaque canvas
        // either, so when CC is on we shrink the band by [captionStripCss] to leave a
        // black strip above the controls for them. Measurements are in Compose px;
        // divide by density for CSS px.
        LaunchedEffect(videoElement, topBarBottomPx, bottomBarTopPx, captionController.enabled) {
            val video = videoElement ?: return@LaunchedEffect
            if (topBarBottomPx > 0f && bottomBarTopPx > topBarBottomPx) {
                val topCss = topBarBottomPx / density
                val strip = if (captionController.enabled) captionStripCss else 0.0
                val heightCss = ((bottomBarTopPx - topBarBottomPx) / density - strip).coerceAtLeast(0.0)
                video.style.setProperty("top", "${topCss}px")
                video.style.setProperty("height", "${heightCss}px")
            }
        }

        // The caption menu is drawn on the canvas, so the <video> above it would hide most of
        // its rows and take their clicks. While the menu is open, cut the video away where the
        // menu sits. The rest of the video lets clicks through to the canvas, so that a click
        // outside the menu closes it.
        LaunchedEffect(videoElement, captionMenuOpen, captionMenuBounds, topBarBottomPx, density) {
            val video = videoElement ?: return@LaunchedEffect
            val hole = captionMenuBounds?.takeIf { captionMenuOpen }
            video.style.setProperty("clip-path", videoClipPath(hole, topBarBottomPx, density))
            video.style.setProperty("pointer-events", if (captionMenuOpen) "none" else "auto")
        }

        DisposableEffect(videoElement, url) {
            val video = videoElement ?: return@DisposableEffect onDispose {}
            var hlsJs: kotlin.js.JsAny? = null
            
            val job = scope.launch {
                if (eventNumber != null) {
                    val ladder = try {
                        ladderResolver.resolve(eventNumber)
                    } catch (e: Exception) {
                        null
                    }
                    renditions = ladder?.renditions
                    if (ladder != null) {
                        val blobUrl = createBlobUrl(ladder.masterPlaylistText, "application/vnd.apple.mpegurl")
                        hlsJs = attachHlsWithAbr(video, blobUrl, nativeUrl = url)
                    } else {
                        hlsJs = attachHlsWithAbr(video, url, nativeUrl = url)
                    }
                } else {
                    hlsJs = attachHlsWithAbr(video, url, nativeUrl = url)
                }
                hlsInstance = hlsJs
            }
            
            onDispose {
                job.cancel()
                hlsJs?.let { destroyHls(it) }
            }
        }
        
        // Nothing changes while the browser tab is hidden: the video goes on loading, so the
        // sound goes on too. Sound alone isn't on offer, because hls.js drops the audio-only
        // tier next to video ones. Loading 160p with a short buffer instead ran dry after 80 s
        // hidden: hls.js refills a full buffer from a timer, which Chrome runs only about once
        // a minute in a hidden tab it takes for silent. A longer buffer would leave the viewer
        // with that much 160p to watch on return, or to load again.

        // Custom Controls Overlay
        var thumbCenterRootX by remember { mutableFloatStateOf(0f) }
        var controlsWidthPx by remember { mutableFloatStateOf(0f) }

        Box(modifier = Modifier.fillMaxSize()) {
            PlayerControlsOverlay(
                modifier = Modifier.fillMaxSize().onGloballyPositioned {
                    controlsWidthPx = it.size.width.toFloat()
                },
                isPlaying = isPlaying,
                durationMs = (duration * 1000).toLong(),
                positionMs = (currentTime * 1000).toLong(),
                isLive = duration <= 0.0,
                isSeekable = duration > 0.0,
                isScrubbing = isScrubbing,
                sliderFraction = scrubFraction,
                onSliderValueChange = { frac ->
                    isScrubbing = true
                    scrubFraction = frac
                },
                onSliderValueChangeFinished = {
                    isScrubbing = false
                    val target = (scrubFraction * duration).toDouble()
                    videoElement?.let { seekVideo(it, target) }
                },
                onPlayPauseToggle = {
                    videoElement?.let { if (isPlaying) pauseVideo(it) else playVideo(it) }
                },
                onJumpToLive = {
                    videoElement?.let { seekVideo(it, duration) }
                },
                onClose = onClose,
                captionLanguage = captionController.selected.translateTo,
                onThumbCenterXChanged = { thumbCenterRootX = it },
                onTopBarBottomChanged = { topBarBottomPx = it },
                onBottomBarTopChanged = { bottomBarTopPx = it },
                onBottomBarHeightChanged = { bottomBarHeightPx = it },
                topRightControls = {
                    PlayerTopRightControls(
                        captionController = captionController,
                        onCaptionMenuOpenChange = { open ->
                            captionMenuOpen = open
                            if (!open) captionMenuBounds = null
                        },
                        onCaptionMenuPositioned = { captionMenuBounds = it },
                        onToggleStats = { showStats = !showStats },
                        qualityMenu = {
                            QualityMenu(
                                renditions = renditions,
                                onSetAuto = { hlsInstance?.let { setHlsLevel(it, -1) } },
                                onPinToRendition = { rendition ->
                                    hlsInstance?.let { hls ->
                                        val level = hlsLevelOfHeight(hls, rendition.height)
                                        if (level >= 0) setHlsLevel(hls, level)
                                    }
                                },
                            )
                        },
                        trailingControls = {
                            TextButton(onClick = {
                                videoElement?.let { togglePip(it) }
                            }) {
                                Text("PiP", color = Color.White)
                            }
                            TextButton(onClick = {
                                videoElement?.let { toggleFullscreenWeb(it) }
                            }) {
                                Text("Fullscreen", color = Color.White)
                            }
                        },
                    )
                }
            )

            // A picture shows only under its own time, never the last spot's under the new one.
            val shownPreview = preview?.takeIf { isScrubbing && it.seconds == previewSeconds }
            if (shownPreview != null) {
                val img = remember(shownPreview) { document.createElement("img") as HTMLImageElement }
                val place = scrubPreviewOffset(thumbCenterRootX, bottomBarTopPx, controlsWidthPx, density)
                SideEffect {
                    img.style.setProperty("left", "${place.x}px")
                    img.style.setProperty("top", "${place.y}px")
                }
                DisposableEffect(img) {
                    img.style.apply {
                        setProperty("position", "absolute")
                        setProperty("box-sizing", "border-box")
                        setProperty("width", "${SCRUB_PREVIEW_WIDTH_CSS}px")
                        setProperty("height", "${SCRUB_PREVIEW_HEIGHT_CSS}px")
                        setProperty("z-index", "100")
                        setProperty("pointer-events", "none")
                        setProperty("border", "2px solid white")
                        setProperty("border-radius", "4px")
                        setProperty("object-fit", "cover")
                        setProperty("background", "black")
                    }
                    img.src = shownPreview.dataUrl
                    document.body?.appendChild(img)
                    onDispose { img.remove() }
                }
            }

            // Sit the captions at the bottom of the player, in the reserved black strip
            // just above the control bar — lifted by the bar's own measured height so
            // they never overlap the controls or hide behind the video.
            val captionBottomDp = captionBottomInsetDp(controlsBarHeightDp = bottomBarHeightPx / density)
            CaptionOverlay(
                captions = captionController.captions,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = captionBottomDp.dp)
            )
        }

        if (showStats) {
            // Recompute stats continuously when shown
            var tick by remember { mutableStateOf(0) }
            LaunchedEffect(isPlaying, showStats) {
                while(true) {
                    kotlinx.coroutines.delay(250)
                    tick++
                }
            }
            
            val currentHeight = videoElement?.let { getVideoHeight(it) }?.takeIf { it > 0 }
            val bufferedAfterMs = videoElement?.let { (getBufferedAfter(it) * 1000).toLong() } ?: 0L
            
            StatsOverlay(
                currentHeight = tick.let { currentHeight },
                bufferedAfterMs = tick.let { bufferedAfterMs },
                renditions = renditions,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 56.dp, start = 8.dp),
            )
        }
    }
}

@JsFun("function toggleFullscreenWeb(video) { if(video.requestFullscreen) video.requestFullscreen(); else if(video.webkitRequestFullscreen) video.webkitRequestFullscreen(); }")
internal external fun toggleFullscreenWeb(video: kotlin.js.JsAny)

@JsFun("function togglePip(video) { if (document.pictureInPictureElement) { document.exitPictureInPicture().catch(function(e){}); } else if (video.requestPictureInPicture) { video.requestPictureInPicture().catch(function(e){}); } }")
internal external fun togglePip(video: kotlin.js.JsAny)
