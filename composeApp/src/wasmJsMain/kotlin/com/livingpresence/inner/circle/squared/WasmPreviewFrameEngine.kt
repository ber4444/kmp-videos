package com.livingpresence.inner.circle.squared

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** The scrub previews' frames: saved ones from IndexedDB, new ones from a hidden 160p player. */
@JsFun("""
function initPreviewEngine() {
    var engine = window.previewEngine = { db: null, hls: null, video: null, url: null, wanted: null };
    var req = window.indexedDB.open("ics_previews", 1);
    req.onupgradeneeded = function(e) {
        var db = e.target.result;
        if (!db.objectStoreNames.contains("frames")) {
            db.createObjectStore("frames", { keyPath: "id" });
        }
    };
    req.onsuccess = function(e) { engine.db = e.target.result; };
}
""")
internal external fun initPreviewEngine()

/**
 * Ends the engine's own player and forgets the frame it was after. It would otherwise go on
 * loading next to the video, and after the screen has closed.
 */
@JsFun("""
function closePreviewEngine() {
    var engine = window.previewEngine;
    if (!engine) return;
    engine.wanted = null;
    engine.url = null; // The next frame asked for starts a new player.
    if (engine.hls) {
        engine.hls.destroy();
        engine.hls = null;
    } else if (engine.video) {
        engine.video.removeAttribute("src");
        engine.video.load();
    }
}
""")
internal external fun closePreviewEngine()

/** The frame saved at [seconds] of the recording [pictureKey] names, as a data URL, or null. */
internal suspend fun savedPreviewFrame(pictureKey: String, seconds: Int): String? =
    suspendCancellableCoroutine { continuation ->
        readPreviewFrame(previewFrameId(pictureKey, seconds)) { continuation.resume(it) }
    }

/**
 * Downloads the frame at [seconds] of [url], saves it and returns it as a data URL. Frames are
 * kept in the browser for good, so [pictureKey] has to name the recording, not only its address.
 *
 * Asking for another frame gives this one up, and then this never returns: the player can only
 * be in one place. Seeks made in quick succession end in a single `seeked` event, so answering
 * the callers in turn gave the oldest the newest one's frame and left the rest waiting for good.
 */
internal suspend fun capturePreviewFrame(pictureKey: String, url: String, seconds: Int): String =
    suspendCancellableCoroutine { continuation ->
        capturePreviewFrame(previewFrameId(pictureKey, seconds), url, seconds) { continuation.resume(it) }
    }

private fun previewFrameId(pictureKey: String, seconds: Int) = "${pictureKey}_$seconds"

@JsFun("""
function readPreviewFrame(frameId, callback) {
    var db = window.previewEngine && window.previewEngine.db;
    if (!db) return callback(null);
    var req = db.transaction("frames", "readonly").objectStore("frames").get(frameId);
    req.onsuccess = function() { callback(req.result ? req.result.dataUrl : null); };
    req.onerror = function() { callback(null); };
}
""")
private external fun readPreviewFrame(frameId: String, callback: (String?) -> Unit)

@JsFun("""
function capturePreviewFrame(frameId, url, seconds, callback) {
    var engine = window.previewEngine;
    if (!engine) return;
    engine.wanted = { frameId: frameId, seconds: seconds, callback: callback };

    if (!engine.video) {
        var video = engine.video = document.createElement("video");
        video.muted = true;
        video.crossOrigin = "anonymous";
        var canvas = document.createElement("canvas");
        canvas.width = 284;
        canvas.height = 160;

        var takeFrame = function() {
            var wanted = engine.wanted;
            if (!wanted || video.seeking || video.readyState < 2) return;
            // The seek may have stepped into its segment, below. Anything further away is an older request's place.
            if (Math.abs(video.currentTime - wanted.seconds) > 1) {
                video.currentTime = wanted.seconds;
                return;
            }
            engine.wanted = null;
            if (engine.hls) engine.hls.stopLoad(); // Or a live stream's playlist is loaded again and again.
            canvas.getContext("2d").drawImage(video, 0, 0, canvas.width, canvas.height);
            var dataUrl = canvas.toDataURL("image/jpeg", 0.5);
            if (engine.db) {
                engine.db.transaction("frames", "readwrite").objectStore("frames")
                    .put({ id: wanted.frameId, dataUrl: dataUrl });
            }
            wanted.callback(dataUrl);
        };
        // A segment may start some 20 ms after its time in the playlist. Safari then at times
        // never ends a seek to that time, and hls.js steps over such a gap only for a video that
        // is playing.
        engine.stepIntoSegment = function() {
            if (!engine.wanted || !video.seeking) return;
            for (var i = 0; i < video.buffered.length; i++) {
                var gap = video.buffered.start(i) - video.currentTime;
                if (gap > 0 && gap < 0.5) {
                    video.currentTime = video.buffered.start(i) + 0.05;
                    return;
                }
            }
        };
        video.addEventListener("seeking", engine.stepIntoSegment); // For a segment loaded earlier.
        video.addEventListener("seeked", takeFrame);
        video.addEventListener("loadeddata", takeFrame); // The start of the video takes no seek.
    }

    if (engine.url !== url) {
        engine.url = url;
        if (window.Hls && window.Hls.isSupported()) {
            // In seconds. By default hls.js buffers 10 minutes of 160p past every frame
            // asked for, next to the video that is playing.
            engine.hls = new window.Hls({ maxMaxBufferLength: 1, startPosition: seconds });
            engine.hls.on(window.Hls.Events.FRAG_BUFFERED, engine.stepIntoSegment);
            engine.hls.loadSource(url);
            engine.hls.attachMedia(engine.video);
        } else {
            engine.video.src = url;
            engine.video.currentTime = seconds;
        }
        return;
    }
    if (engine.video.readyState > 0) engine.video.currentTime = seconds;
    if (engine.hls) {
        engine.hls.config.startPosition = seconds; // For a playlist that is still on its way.
        engine.hls.startLoad(seconds); // Gives up the segment of the last request.
    }
}
""")
private external fun capturePreviewFrame(frameId: String, url: String, seconds: Int, callback: (String) -> Unit)
