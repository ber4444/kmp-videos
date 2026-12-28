package com.livingpresence.inner.circle.squared

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.Image
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64

/**
 * The picture for a gallery tile: the frame at 1 s of the stream at [url]. Null if the stream
 * can't be played, or the browser won't let its picture be copied.
 *
 * It is a copy for Compose to draw. The video itself would have to lie on the page, over the
 * canvas, and nothing on the canvas shows through it: that hid the LIVE badge, and the Back
 * and Sign out buttons wherever a tile passed under them.
 */
internal suspend fun loadGalleryStill(url: String): ImageBitmap? {
    val dataUrl = suspendCancellableCoroutine<String?> { continuation ->
        val still = startGalleryStill(url) { continuation.resume(it) }
        continuation.invokeOnCancellation { endGalleryStill(still) }
    } ?: return null
    return runCatching {
        Image.makeFromEncoded(Base64.decode(dataUrl.substringAfter(','))).toComposeImageBitmap()
    }.getOrNull()
}

/**
 * Loads no more than one frame takes, answers [onFrame] with it once, as a data URL, and lets
 * go of the video.
 *
 * hls.js goes on filling the buffer of a paused video, by default until it holds 10 minutes:
 * 300 segments and 22 MB of 160p for one still. `maxMaxBufferLength`, in seconds, ends that.
 * It doesn't keep a live stream's playlist from being loaded again every few seconds, but the
 * end of the player does.
 */
@JsFun("""
function startGalleryStill(url, onFrame) {
    var video = document.createElement("video");
    video.muted = true;
    video.playsInline = true;
    video.crossOrigin = "anonymous"; // Or a browser that plays the stream itself lets nobody copy it.
    var still = { hls: null, ended: false };
    still.end = function() {
        if (still.ended) return;
        still.ended = true;
        if (still.hls) still.hls.destroy();
        video.removeAttribute("src");
        video.load();
    };
    var finish = function(dataUrl) {
        if (still.ended) return;
        still.end();
        onFrame(dataUrl);
    };
    var takeFrame = function() {
        if (still.ended || video.seeking || video.readyState < 2) return;
        var dataUrl = null;
        try {
            // A tile is seldom wider, and a feed extra may be 1080p.
            var scale = Math.min(1, 960 / video.videoWidth);
            var canvas = document.createElement("canvas");
            canvas.width = Math.round(video.videoWidth * scale);
            canvas.height = Math.round(video.videoHeight * scale);
            canvas.getContext("2d").drawImage(video, 0, 0, canvas.width, canvas.height);
            dataUrl = canvas.toDataURL("image/jpeg", 0.8);
        } catch (e) {}
        finish(dataUrl);
    };
    video.addEventListener("seeked", takeFrame);

    if (window.Hls && window.Hls.isSupported()) {
        video.addEventListener("loadeddata", takeFrame);
        // As the start position, not as a seek once the playlist is there: by then a live event
        // is already loading its newest segment.
        var hls = still.hls = new window.Hls({ maxMaxBufferLength: 1, startPosition: 1 });
        hls.on(window.Hls.Events.ERROR, function(event, data) { if (data.fatal) finish(null); });
        hls.loadSource(url);
        hls.attachMedia(video);
    } else if (video.canPlayType("application/vnd.apple.mpegurl")) {
        // Not "loadeddata": a live stream starts without a seek, and its picture was still black then.
        video.addEventListener("timeupdate", takeFrame);
        video.addEventListener("error", function() { finish(null); });
        video.src = url;
        video.currentTime = 1;
        video.play().catch(function(){}); // An iPhone loads no picture until it plays.
    } else {
        finish(null);
    }
    return still;
}
""")
private external fun startGalleryStill(url: String, onFrame: (String?) -> Unit): kotlin.js.JsAny

@JsFun("function endGalleryStill(still) { still.end(); }")
private external fun endGalleryStill(still: kotlin.js.JsAny)
