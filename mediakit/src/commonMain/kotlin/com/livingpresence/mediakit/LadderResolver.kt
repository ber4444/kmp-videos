package com.livingpresence.mediakit

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Probes an event's sibling renditions just-in-time and resolves a synthesized
 * multivariant (ABR ladder) playlist for them.
 *
 * The production server advertises only one 720p variant in its master playlist,
 * but four segment-aligned siblings exist (`_360p`, `_160p`, `_aac`). This probes
 * each tier's playlist in parallel, extracts its measured attributes + the
 * fresh (rotating) chunklist URI, and hands them to [LadderSynthesizer]. The
 * result is a real ABR ladder the player adapts across.
 *
 * Per [plan.md] Ground truth: chunklist `w`-tokens rotate, so resolution happens
 * at playback start. Renditions that 404 are omitted (an event may degrade to
 * fewer tiers).
 *
 * An overloaded server answers slowly, and not for every tier alike. Playing 720p alone
 * would be the worst outcome then, so a tier for a slow link is waited for longer.
 */
public class LadderResolver(
    private val httpClient: HttpClient,
    private val config: MediaKitConfig = MediaKitConfig.Default,
) {
    /**
     * Resolve the ladder for [eventNumber], returning the multivariant playlist
     * text and the list of renditions that were successfully probed. Returns
     * null if no rendition could be probed (caller falls back to the base URL).
     */
    public suspend fun resolve(eventNumber: Int): ResolvedLadder? {
        val renditions = probeRenditions(eventNumber)
        if (renditions.isEmpty()) return null
        return ResolvedLadderBuilder.build(renditions)
    }

    /**
     * Probe all rendition tiers in parallel; 404s/parse failures are dropped.
     *
     * Tiers that haven't answered after [USUAL_WAIT_MS] are left out, unless there is
     * nothing for a slow link among those that have. Then it waits up to [LONGEST_WAIT_MS].
     */
    public suspend fun probeRenditions(eventNumber: Int): List<ProbedRendition> =
        coroutineScope {
            val probes = RenditionTier.entries.associateWith { tier -> async { probeTier(eventNumber, tier) } }
            withTimeoutOrNull(USUAL_WAIT_MS) { probes.values.awaitAll() }
            val lowTiers = LOW_TIERS.mapNotNull(probes::get)
            withTimeoutOrNull(LONGEST_WAIT_MS - USUAL_WAIT_MS) {
                while (lowTiers.none { it.isCompleted && it.await() != null } && lowTiers.any { it.isActive }) {
                    delay(LOOK_MS)
                }
            }
            probes.values.mapNotNull { probe ->
                if (probe.isCompleted) probe.await() else null.also { probe.cancel() }
            }
        }

    /** Asks again after a failure that may pass, until [probeRenditions] stops waiting. */
    private suspend fun probeTier(eventNumber: Int, tier: RenditionTier): ProbedRendition? {
        val masterUrl = config.renditionUrl(eventNumber, tier)
        var masterText: String? = null
        while (masterText == null) {
            try {
                val response = httpClient.get(masterUrl)
                if (response.status.isSuccess()) {
                    masterText = response.bodyAsText()
                } else if (response.status.value < 500) {
                    return null
                }
            } catch (_: Exception) {
                // No answer. Ask again below, unless nobody waits for one any more.
                currentCoroutineContext().ensureActive()
            }
            if (masterText == null) delay(RETRY_MS)
        }

        val variants = PlaylistInspector.parseMaster(masterText)
        val primary = variants.firstOrNull { !it.isIFrameOnly } ?: return null

        // Resolve the chunklist URI against the master's base URL (it may be
        // relative). Wowza emits relative names like chunklist_w<TOKEN>_DVR.m3u8.
        val resolvedChunklist = resolveUri(masterUrl, primary.uri)

        return ProbedRendition(
            tier = tier,
            bandwidthBitsPerSecond = primary.bandwidthBitsPerSecond.takeIf { it > 0 }
                ?: defaultBandwidth(tier),
            width = parseWidth(primary.resolution, tier),
            height = parseHeight(primary.resolution, tier),
            codecs = primary.codecs ?: defaultCodecs(tier),
            chunklistUri = resolvedChunklist,
        )
    }

    /** Resolve a possibly-relative [reference] URI against [base]. */
    private fun resolveUri(base: String, reference: String): String {
        if (reference.startsWith("http://") || reference.startsWith("https://")) return reference
        val baseDir = base.substringBeforeLast('/', "")
        return "$baseDir/$reference"
    }

    private fun defaultBandwidth(tier: RenditionTier): Int = when (tier) {
        RenditionTier.P720 -> 1_000_000
        RenditionTier.P360 -> 507_000
        RenditionTier.P160 -> 262_000
        RenditionTier.AUDIO -> 51_000
    }

    private fun defaultCodecs(tier: RenditionTier): String = when (tier) {
        RenditionTier.AUDIO -> "mp4a.40.2"
        else -> "avc1.42c01f,mp4a.40.2"
    }

    private fun parseWidth(resolution: String?, tier: RenditionTier): Int {
        if (tier == RenditionTier.AUDIO) return 0
        return resolution?.substringBefore('x')?.toIntOrNull() ?: when (tier) {
            RenditionTier.P720 -> 1280
            RenditionTier.P360 -> 640
            RenditionTier.P160 -> 284
            RenditionTier.AUDIO -> 0
        }
    }

    private fun parseHeight(resolution: String?, tier: RenditionTier): Int {
        if (tier == RenditionTier.AUDIO) return 0
        return resolution?.substringAfter('x')?.toIntOrNull() ?: when (tier) {
            RenditionTier.P720 -> 720
            RenditionTier.P360 -> 360
            RenditionTier.P160 -> 160
            RenditionTier.AUDIO -> 0
        }
    }
}

private const val USUAL_WAIT_MS = 3_000L
private const val LONGEST_WAIT_MS = 8_000L
private const val RETRY_MS = 500L
private const val LOOK_MS = 50L
private val LOW_TIERS = listOf(RenditionTier.P360, RenditionTier.P160)

/** The synthesized ladder plus the renditions it was built from. */
public data class ResolvedLadder(
    public val masterPlaylistText: String,
    public val renditions: List<ProbedRendition>,
)

private object ResolvedLadderBuilder {
    fun build(renditions: List<ProbedRendition>): ResolvedLadder =
        ResolvedLadder(
            masterPlaylistText = LadderSynthesizer.synthesize(renditions),
            renditions = renditions.sortedByDescending { it.bandwidthBitsPerSecond },
        )
}
