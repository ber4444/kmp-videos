package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScrubPreviewGateTest {
    private fun rendition(tier: RenditionTier, bandwidth: Int) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = bandwidth,
        width = 0,
        height = 0,
        codecs = "mp4a.40.2",
        chunklistUri = "https://media.example/live/event16${tier.urlSuffix}/chunklist_DVR.m3u8",
    )

    private val p720 = rendition(RenditionTier.P720, 1_059_712)
    private val p360 = rendition(RenditionTier.P360, 600_000)
    private val p160 = rendition(RenditionTier.P160, 288_000)
    private val audio = rendition(RenditionTier.AUDIO, 51_000)
    private val ladder = listOf(p720, p360, p160, audio)
    private val gate = ScrubPreviewGate()

    private fun mayDownloadOn(tier: ProbedRendition, renditions: List<ProbedRendition>? = ladder) =
        gate.mayDownload(tier.bandwidthBitsPerSecond.toDouble(), renditions)

    @Test
    fun aLinkThatCarriesMoreThanTheLowestTierHasRoomForPreviews() {
        assertTrue(mayDownloadOn(p720))
        assertTrue(mayDownloadOn(p360))
    }

    @Test
    fun onTheLowestVideoTierOrSoundOnlyThePlayerKeepsTheLinkToItself() {
        assertFalse(mayDownloadOn(p160))
        assertFalse(mayDownloadOn(audio))
    }

    @Test
    fun aTimeoutEndsTheDownloadsForThatDragOnly() {
        gate.timedOut()
        assertFalse(mayDownloadOn(p720))
        gate.dragEnded()
        assertTrue(mayDownloadOn(p720))
    }

    @Test
    fun withNoLadderOrNoTierKnownYetItTries() {
        assertTrue(mayDownloadOn(p720, renditions = null))
        assertTrue(gate.mayDownload(0.0, ladder))
        assertTrue(mayDownloadOn(p160, renditions = listOf(p160, audio)), "the only video tier says nothing about the link")
    }

    private fun mayDownloadAt(linkKbps: Int, tier: ProbedRendition) =
        gate.mayDownload(tier.bandwidthBitsPerSecond.toDouble(), ladder, linkBitrate = linkKbps * 1000.0)

    @Test
    fun aMeasuredLinkNeedsRoomBesideTheVideo() {
        assertFalse(mayDownloadAt(1_250, p720), "720p takes nearly all of it")
        assertTrue(mayDownloadAt(1_750, p720))
        assertFalse(mayDownloadAt(820, p360))
        assertTrue(mayDownloadAt(1_250, p360))
    }

    @Test
    fun aViewerWhoChoseTheLowestTierOnAFastLinkStillGetsPreviews() {
        assertTrue(mayDownloadAt(5_000, p160))
        gate.timedOut()
        assertFalse(mayDownloadAt(5_000, p160))
    }

    @Test
    fun aLinkNotMeasuredYetLeavesItToTheTier() {
        assertTrue(gate.mayDownload(p360.bandwidthBitsPerSecond.toDouble(), ladder, linkBitrate = Double.NaN))
        assertFalse(gate.mayDownload(p160.bandwidthBitsPerSecond.toDouble(), ladder, linkBitrate = 0.0))
    }

    @Test
    fun nearbySpotsShareAPreview() {
        assertEquals(600_000L, scrubPreviewPosition(600_000L))
        assertEquals(600_000L, scrubPreviewPosition(601_999L))
        assertEquals(602_000L, scrubPreviewPosition(602_000L))
    }
}
