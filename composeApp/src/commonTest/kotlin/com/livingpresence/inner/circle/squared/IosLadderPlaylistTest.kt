package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosLadderPlaylistTest {
    private val base = "https://media.example/live"

    private fun rendition(tier: RenditionTier, bandwidth: Int, width: Int, height: Int) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = bandwidth,
        width = width,
        height = height,
        codecs = if (tier == RenditionTier.AUDIO) "mp4a.40.2" else "avc1.42c01f,mp4a.40.2",
        chunklistUri = "$base/event16${tier.urlSuffix}/chunklist_DVR.m3u8",
    )

    private val p720 = rendition(RenditionTier.P720, 1_059_712, 1280, 720)
    private val p360 = rendition(RenditionTier.P360, 488_000, 640, 360)
    private val p160 = rendition(RenditionTier.P160, 190_000, 284, 160)
    private val audio = rendition(RenditionTier.AUDIO, 51_000, 0, 0)

    @Test
    fun theLadderListsEveryTierWithItsAbsoluteChunklist() {
        val tiers = listOf(p720, p360, p160, audio)
        val playlist = assertNotNull(iosLadderPlaylist(tiers))

        assertTrue(playlist.startsWith("#EXTM3U"))
        tiers.forEach { assertTrue(it.chunklistUri in playlist, it.chunklistUri) }
        assertEquals(4, playlist.lines().count { it.startsWith("#EXT-X-STREAM-INF") })
    }

    @Test
    fun theAudioOnlyTierIsTheLowestRungSoASlowLinkKeepsTheSound() {
        val streams = assertNotNull(iosLadderPlaylist(listOf(audio, p720, p360, p160)))
            .lines().filter { it.startsWith("#EXT-X-STREAM-INF") }

        assertTrue("CODECS=\"mp4a.40.2\"" in streams.last(), streams.last())
        assertFalse("RESOLUTION" in streams.last(), streams.last())
    }

    @Test
    fun oneTierAloneHasNothingToAdaptBetween() {
        assertNull(iosLadderPlaylist(listOf(p720)))
        assertNull(iosLadderPlaylist(emptyList()))
    }

    @Test
    fun onlyTheAudioTiersBitrateCountsAsSoundOnly() {
        val ladder = listOf(p720, p360, p160, audio)

        assertTrue(isAudioOnlyBitrate(audio.bandwidthBitsPerSecond.toDouble(), ladder))
        listOf(p720, p360, p160).forEach {
            assertFalse(isAudioOnlyBitrate(it.bandwidthBitsPerSecond.toDouble(), ladder), it.tier.name)
        }
    }

    @Test
    fun anUnknownBitrateOrLadderIsNotSoundOnly() {
        assertFalse(isAudioOnlyBitrate(0.0, listOf(p720, audio)))
        assertFalse(isAudioOnlyBitrate(-1.0, listOf(p720, audio)))
        assertFalse(isAudioOnlyBitrate(51_000.0, null))
        assertFalse(isAudioOnlyBitrate(51_000.0, emptyList()))
    }
}
