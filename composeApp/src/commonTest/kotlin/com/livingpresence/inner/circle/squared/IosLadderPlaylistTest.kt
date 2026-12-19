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
    fun theLadderListsEveryVideoTierWithItsAbsoluteChunklist() {
        val playlist = assertNotNull(iosLadderPlaylist(listOf(p720, p360, p160, audio)))

        assertTrue(playlist.startsWith("#EXTM3U"))
        listOf(p720, p360, p160).forEach { assertTrue(it.chunklistUri in playlist, it.chunklistUri) }
        assertEquals(3, playlist.lines().count { it.startsWith("#EXT-X-STREAM-INF") })
    }

    @Test
    fun theAudioOnlyTierIsLeftOutSoAvPlayerNeverDropsThePicture() {
        val playlist = assertNotNull(iosLadderPlaylist(listOf(p720, p360, p160, audio)))

        assertFalse(audio.chunklistUri in playlist)
    }

    @Test
    fun aSingleVideoTierHasNothingToAdaptBetween() {
        assertNull(iosLadderPlaylist(listOf(p720, audio)))
        assertNull(iosLadderPlaylist(emptyList()))
    }
}
