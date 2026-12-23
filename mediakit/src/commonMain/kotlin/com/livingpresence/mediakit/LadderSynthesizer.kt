package com.livingpresence.mediakit

/**
 * Builds a spec-correct multivariant (master) playlist from the unadvertised
 * sibling renditions the Wowza server exposes per event. The server's own
 * master advertises only the 720p variant; this turns 720p/360p/160p/audio-only
 * into a real ABR ladder that ExoPlayer's `AdaptiveTrackSelection` adapts across.
 *
 * Output is consumed via a `data:` URI handed to `HlsMediaSource`
 * (Phase 3). Audio-only renditions are emitted as both a video variant (with no
 * `RESOLUTION`) and — when it is the sole audio source — referenced implicitly;
 * per Apple's ladder guidance the audio-only tier is the bottom of the ladder.
 *
 * **Declared bitrates.** Each variant declares the `BANDWIDTH` the server's own
 * playlist gives for that rendition, unchanged, and no `AVERAGE-BANDWIDTH`.
 * The server's figures run low (measured December 2026: 720p declares 1060 kbps
 * and averages about 1169; 160p declares 288 and averages about 356), but raising
 * them here made iOS open a 500 kbps link on sound only, with no picture at all,
 * so they stay as the server sends them. `AVERAGE-BANDWIDTH` used to be written as
 * 90% of `BANDWIDTH`, a guess that put every tier further below what it really
 * uses, and players that read it (AVPlayer, and hls.js on the web while its buffer
 * is healthy) then picked tiers the link couldn't carry. Without it they size every
 * tier by `BANDWIDTH`. ExoPlayer always did, because Media3's `Format.bitrate`
 * prefers `BANDWIDTH` over `AVERAGE-BANDWIDTH`, so Android doesn't change. Correct
 * figures belong on the server, which knows what its encoder produces.
 */
public object LadderSynthesizer {

    /**
     * Pure synthesis: emit multivariant playlist text for [renditions].
     *
     * Renditions are sorted highest-bandwidth-first (per RFC 8216 §6.3.1
     * guidance that variants appear in decreasing bandwidth). Renditions with
     * missing/zero bandwidth are dropped, as are duplicate tiers. The result is
     * a deterministic string suitable for golden-file comparison.
     */
    public fun synthesize(renditions: List<ProbedRendition>): String {
        val uniqueByTier = renditions
            .filter { it.bandwidthBitsPerSecond > 0 && it.chunklistUri.isNotBlank() }
            .distinctBy { it.tier }
            .sortedByDescending { it.bandwidthBitsPerSecond }

        if (uniqueByTier.isEmpty()) return emptyMaster()

        return buildString {
            appendLine(HEADER)
            appendLine(VERSION)
            appendLine(INDEPENDENT_SEGMENTS)
            appendLine()
            for (rendition in uniqueByTier) {
                append(streamInfLine(rendition))
                appendLine(rendition.chunklistUri)
            }
        }
    }

    private fun streamInfLine(rendition: ProbedRendition): String {
        val attrs = buildList {
            add("BANDWIDTH=${rendition.bandwidthBitsPerSecond}")
            rendition.resolutionAttribute?.let { add("RESOLUTION=$it") }
            add("CODECS=\"${rendition.codecs}\"")
        }
        return "#EXT-X-STREAM-INF:${attrs.joinToString(",")}\n"
    }

    private fun emptyMaster(): String =
        buildString {
            appendLine(HEADER)
            appendLine(VERSION)
        }

    private const val HEADER = "#EXTM3U"
    private const val VERSION = "#EXT-X-VERSION:6"

    /**
     * Every segment starts with a key frame, in every rendition, so a player can
     * change tier at a segment boundary. Without this Media3 assumes otherwise:
     * to change tier it loads again the segment the previous tier ends with, and
     * keeps the old tier if playback has already read into it. On a link too slow
     * for 720p the buffer is always that short, so playback that started there
     * stayed there.
     */
    private const val INDEPENDENT_SEGMENTS = "#EXT-X-INDEPENDENT-SEGMENTS"
}
