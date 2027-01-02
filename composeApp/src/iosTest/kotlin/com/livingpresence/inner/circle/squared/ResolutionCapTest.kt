package com.livingpresence.inner.circle.squared

import cnames.supported.AVPlayerBridge
import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGSizeMake
import kotlin.test.Test
import kotlin.test.assertEquals

/** The largest tier AVPlayer may load for a picture of a given size on screen. */
@OptIn(ExperimentalForeignApi::class)
internal class ResolutionCapTest {

    private val ladder = iosLadderPlaylist(
        listOf(
            tier(RenditionTier.P720, 1_060_000, 1280, 720),
            tier(RenditionTier.P360, 507_000, 640, 360),
            tier(RenditionTier.P160, 262_000, 284, 160),
            tier(RenditionTier.AUDIO, 51_000, 0, 0),
        ),
    )

    private fun tier(tier: RenditionTier, bandwidth: Int, width: Int, height: Int) =
        ProbedRendition(tier, bandwidth, width, height, "avc1.42c01f,mp4a.40.2", "https://example.com/$height.m3u8")

    private fun cap(width: Int, height: Int, ladder: String? = this.ladder): Pair<Int, Int> =
        AVPlayerBridge.resolutionCapForPixels(CGSizeMake(width.toDouble(), height.toDouble()), ladder)
            .useContents { this.width.toInt() to this.height.toInt() }

    @Test
    fun anIphoneHeldUprightGets720p() {
        // The whole screen of an iPhone 18 Pro, and only the picture's part of it.
        assertEquals(1280 to 720, cap(1206, 2622))
        assertEquals(1280 to 720, cap(1206, 679))
        // An iPhone SE, the narrowest there is.
        assertEquals(1280 to 720, cap(750, 1334))
    }

    @Test
    fun aPictureLargerThanEveryTierRulesNoneOut() {
        assertEquals(2622 to 1206, cap(2622, 1206))
    }

    @Test
    fun aSmallPictureGetsNoMoreThanItNeeds() {
        assertEquals(640 to 360, cap(600, 338))
        assertEquals(284 to 160, cap(280, 158))
    }

    @Test
    fun aTierThatIsAHairSmallerThanThePictureFillsIt() {
        assertEquals(640 to 360, cap(650, 366))
        assertEquals(1280 to 720, cap(660, 372))
    }

    @Test
    fun withoutALadderThePixelsAreTheCap() {
        assertEquals(1206 to 679, cap(1206, 679, ladder = null))
    }

    @Test
    fun aViewThatIsNotLaidOutYetSetsNoCap() {
        assertEquals(0 to 0, cap(0, 0))
    }
}
