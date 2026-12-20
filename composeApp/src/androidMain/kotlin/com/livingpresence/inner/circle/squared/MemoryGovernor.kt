package com.livingpresence.inner.circle.squared

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl

/**
 * Memory governance for playback (plan.md Phase 4): adapts buffer sizing to the
 * device's RAM and reacts to [ComponentCallbacks2][android.content.ComponentCallbacks2]
 * trim levels by shedding decoder/cache memory in tiers.
 */
internal object MemoryGovernor {

    /**
     * A [DefaultLoadControl] tuned to the device: low-RAM devices get tighter
     * buffers (10–30 s), kept even past the target buffer size; everything else
     * uses ExoPlayer's streaming defaults. The 10 and 30 s are documented tunables,
     * not measurements: the smaller buffer is what saves the memory.
     *
     * How much has to be loaded before playback starts, and before it resumes after
     * a stall, is Media3's default on every device (1 s and 2 s in Media3 1.11).
     * Low-RAM devices used to wait for 1.5 s and 3 s, a second longer than any other
     * phone after a stall (#173), though the waits cost no memory. In a low-RAM
     * emulator run with the link cut for 20 s, the freeze came almost all from the
     * small buffer running out, and playback resumed 1.7 s after the link returned,
     * so this shortens only that last part. If `stall` lines from [PlaybackMeter]
     * show repeated short stalls on a low-RAM phone, raise the rebuffer value here
     * rather than the buffer, and say so.
     *
     * On both, "local playback" gets the streaming durations. Media3 decides what is
     * local by the scheme of the item's URI, and counts `data:` as local. The
     * synthesized ladder is a `data:` URI ([LadderMediaSourceBuilder]), but its
     * segments come over the network. With Media3's local defaults the player filled
     * its buffer to 50 s, loaded nothing until about 1 s was left, then filled it
     * again, so any network delay at that moment could stall the video. Nothing the
     * app plays is really local: downloads play from the cache under their `https:`
     * URIs.
     */
    @UnstableApi
    fun adaptiveLoadControl(context: Context): DefaultLoadControl {
        val isLowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.isLowRamDevice == true
        val builder = DefaultLoadControl.Builder()
        if (isLowRam) {
            builder
                // Sets local playback's durations too, as does the priority below.
                .setBufferDurationsMs(
                    /* minBufferMs = */ 10_000,
                    /* maxBufferMs = */ 30_000,
                    /* bufferForPlaybackMs = */ DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                    /* bufferForPlaybackAfterRebufferMs = */
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                )
                .setTargetBufferBytes(DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
        } else {
            // Not setBufferDurationsMs: called alone, it also gives local playback the
            // streaming size priority (size over time). Media3's size target for local
            // video is about a seventh of the streaming one and has no setter of its own,
            // so it would then end loading early on a high-bitrate stream. With local
            // playback's own priority (time over size), the target isn't a limit.
            builder.setBufferDurationsMsForLocalPlayback(
                /* minBufferMs = */ DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                /* maxBufferMs = */ DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                /* bufferForPlaybackAfterRebufferMs = */
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
        }
        return builder.build()
    }

    /**
     * A sheddable memory target (the thumbnail frame engine). Extracted as an
     * interface so the trim-tier logic is unit-testable without an Android Context.
     */
    fun interface TrimTarget {
        fun apply(tier: TrimTier)
    }

    enum class TrimTier { SHRINK, RELEASE }

    /**
     * Memory tier applied on `onTrimMemory`. MODERATE → shrink the thumbnail LRU;
     * LOW → also release the shared PreviewFrameEngine; CRITICAL → (foreground
     * player only — the service keeps the playback player).
     */
    fun onTrim(level: Int, target: TrimTarget?) {
        val tier = tierFor(level) ?: return
        target?.apply(tier)
    }

    /** The trim action for a given [ComponentCallbacks2][android.content.ComponentCallbacks2] level. */
    fun tierFor(level: Int): TrimTier? = when (level) {
        in MODERATE_RANGE -> TrimTier.SHRINK
        in LOW_RANGE -> TrimTier.RELEASE
        else -> null
    }

    // Trim-level mapping (ComponentCallbacks2 constants):
    //   RUNNING_MODERATE=5, RUNNING_LOW=10           → SHRINK the thumbnail LRU
    //   RUNNING_CRITICAL=15, MODERATE=60,
    //   COMPLETE=80, UI_HIDDEN=20                    → RELEASE the frame engine
    //   BACKGROUND=40 (process in background, not a
    //   memory-pressure signal we act on here)       → no-op
    //
    // Every level except UI_HIDDEN was deprecated in API 35: the platform stopped
    // *delivering* them there, and `onTrimMemory` now only ever reports UI_HIDDEN.
    // They are kept, not replaced, because minSdk is 23 — on API 23..34 (still the
    // bulk of installs) these are the only memory-pressure signal the app gets, and
    // on API 35+ the constants simply never match. There is no newer API to move to;
    // the platform's answer is UI_HIDDEN, which the RELEASE tier already handles.
    @Suppress("DEPRECATION")
    private val MODERATE_RANGE = setOf(
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
    )

    @Suppress("DEPRECATION")
    private val LOW_RANGE = setOf(
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        ComponentCallbacks2.TRIM_MEMORY_MODERATE,
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
    )
}

/** Adapts a [PreviewFrameEngine] to the [MemoryGovernor.TrimTarget] interface. */
internal fun PreviewFrameEngine.asTrimTarget(): MemoryGovernor.TrimTarget =
    MemoryGovernor.TrimTarget { tier ->
        when (tier) {
            MemoryGovernor.TrimTier.SHRINK -> trimToCount(keep = 8)
            MemoryGovernor.TrimTier.RELEASE -> release()
        }
    }
