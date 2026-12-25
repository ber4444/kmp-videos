package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.*
import kotlinx.browser.document
import kotlinx.browser.window

@JsFun("""
function initPreviewEngine() {
    window.previewEngine = {
        db: null,
        hls: null,
        video: null,
        canvas: null,
        ctx: null,
        currentKey: null,
        resolves: [],
        initDb: function() {
            var req = window.indexedDB.open("ics_previews", 1);
            req.onupgradeneeded = function(e) {
                var db = e.target.result;
                if (!db.objectStoreNames.contains("frames")) {
                    db.createObjectStore("frames", { keyPath: "id" });
                }
            };
            req.onsuccess = function(e) {
                window.previewEngine.db = e.target.result;
            };
        },
        getFrame: function(pictureKey, url, timestamp, callback) {
            var frameId = pictureKey + "_" + Math.floor(timestamp);
            
            // Check cache
            if (window.previewEngine.db) {
                var tx = window.previewEngine.db.transaction("frames", "readonly");
                var store = tx.objectStore("frames");
                var req = store.get(frameId);
                req.onsuccess = function(e) {
                    if (req.result) {
                        callback(req.result.dataUrl);
                        return;
                    }
                    window.previewEngine.extract(pictureKey, url, timestamp, frameId, callback);
                };
                req.onerror = function() {
                    window.previewEngine.extract(pictureKey, url, timestamp, frameId, callback);
                };
            } else {
                window.previewEngine.extract(pictureKey, url, timestamp, frameId, callback);
            }
        },
        extract: function(pictureKey, url, timestamp, frameId, callback) {
            var engine = window.previewEngine;
            if (!engine.video) {
                engine.video = document.createElement("video");
                engine.video.muted = true;
                engine.video.crossOrigin = "anonymous";
                engine.canvas = document.createElement("canvas");
                engine.canvas.width = 284;
                engine.canvas.height = 160;
                engine.ctx = engine.canvas.getContext("2d");
                
                engine.video.addEventListener('seeked', function() {
                    if (engine.resolves.length > 0) {
                        var cb = engine.resolves.shift();
                        engine.ctx.drawImage(engine.video, 0, 0, engine.canvas.width, engine.canvas.height);
                        var dataUrl = engine.canvas.toDataURL("image/jpeg", 0.5);
                        
                        // Cache it
                        if (engine.db) {
                            var tx = engine.db.transaction("frames", "readwrite");
                            tx.objectStore("frames").put({ id: engine.currentFrameId, dataUrl: dataUrl });
                        }
                        cb(dataUrl);
                    }
                });
            }
            
            if (engine.currentKey !== pictureKey) {
                if (engine.hls) engine.hls.destroy();
                engine.currentKey = pictureKey;
                if (window.Hls && window.Hls.isSupported()) {
                    // In seconds. By default hls.js buffers 10 minutes of 160p past every
                    // frame asked for, next to the video that is playing.
                    engine.hls = new window.Hls({ maxMaxBufferLength: 1 });
                    engine.hls.loadSource(url);
                    engine.hls.attachMedia(engine.video);
                } else {
                    engine.video.src = url;
                }
            }
            
            engine.currentFrameId = frameId;
            engine.resolves.push(callback);
            engine.video.currentTime = timestamp;
        }
    };
    window.previewEngine.initDb();
}
""")
internal external fun initPreviewEngine()

/** Ends the engine's own player, which would otherwise go on loading once the screen has closed. */
@JsFun("""
function closePreviewEngine() {
    var engine = window.previewEngine;
    if (!engine || !engine.hls) return;
    engine.hls.destroy();
    engine.hls = null;
    engine.currentKey = null; // The next frame asked for starts a new one.
}
""")
internal external fun closePreviewEngine()

/**
 * Hands [callback] the frame at [timestamp] seconds of [url], as a data URL. Frames are kept
 * in the browser for good, so [pictureKey] has to name the recording, not only its address.
 */
@JsFun("""
function requestFrame(pictureKey, url, timestamp, callback) {
    if (window.previewEngine) {
        window.previewEngine.getFrame(pictureKey, url, timestamp, callback);
    }
}
""")
internal external fun requestFrame(pictureKey: String, url: String, timestamp: Double, callback: (String) -> Unit)
