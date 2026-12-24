package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal class CarPlaybackTest {

    private fun rendition(tier: RenditionTier) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = 51_000,
        width = 0,
        height = 0,
        codecs = "mp4a.40.2",
        chunklistUri = "https://streams.example/${tier.name}.m3u8",
    )

    @Test
    fun soundAloneComesFromTheAudioTier() {
        val ladder = listOf(RenditionTier.P720, RenditionTier.P160, RenditionTier.AUDIO).map(::rendition)
        assertEquals("https://streams.example/AUDIO.m3u8", ladder.audioOnlyUri())
    }

    @Test
    fun aLadderWithoutAnAudioTierHasNone() = assertNull(listOf(rendition(RenditionTier.P720)).audioOnlyUri())

    @Test
    fun theCarHearsWhatPlaysAndWhenNothingDoes() {
        assertNull(EngineState().toCarNowPlaying())
        val playing = EngineState(
            EngineItem("https://streams.example/a.m3u8", "Spring concert", eventNumber = null),
            isPlaying = true,
            positionMs = 60_000,
            durationMs = 3_600_000,
        ).toCarNowPlaying()!!
        assertEquals("Spring concert", playing.title)
        assertEquals(-1, playing.eventNumber, "in no feed")
        assertEquals(60_000, playing.positionMs)
        assertEquals(3_600_000, playing.durationMs)
    }
}
