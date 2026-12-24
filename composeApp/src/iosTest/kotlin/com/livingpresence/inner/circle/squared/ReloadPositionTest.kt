package com.livingpresence.inner.circle.squared

import cnames.supported.AVPlayerBridge
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSURL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Where a reload carries on, for an item that never loads: port 1 refuses connections, as
 * a stream does in an outage.
 */
@OptIn(ExperimentalForeignApi::class)
internal class ReloadPositionTest {

    private val asked = mutableListOf<Double>()

    private val bridge = AVPlayerBridge(uRL = NSURL.URLWithString("http://127.0.0.1:1/playlist.m3u8")!!).apply {
        setReloadsAtLiveEdge { position, _, _ ->
            asked += position
            false
        }
    }

    private fun seekTo(seconds: Double) = bridge.seekToTime(CMTimeMakeWithSeconds(seconds, 600))

    @Test
    fun aReloadGoesToTheSpotTheViewerMovedToDuringAnOutage() {
        seekTo(3000.0)
        bridge.reloadWithLadder(null)
        assertEquals(listOf(3000.0), asked)
        assertTrue(bridge.isSeeking(), "the slider stays at the target until the new item is there")
    }

    @Test
    fun theNewestOfSeveralMovesWins() {
        seekTo(3000.0)
        seekTo(1200.0)
        bridge.reloadWithLadder(null)
        assertEquals(listOf(1200.0), asked)
    }

    @Test
    fun aSecondReloadBeforeTheFirstHasLoadedKeepsTheSpot() {
        seekTo(3000.0)
        bridge.reloadWithLadder(null)
        bridge.reloadWithLadder(null)
        assertEquals(listOf(3000.0, 3000.0), asked)
    }

    @Test
    fun withNoMoveAReloadGoesByTheCurrentTime() {
        bridge.reloadWithLadder(null)
        assertEquals(listOf(0.0), asked.map { if (it.isNaN()) 0.0 else it })
        assertEquals(0.0, CMTimeGetSeconds(bridge.currentTime()))
    }
}
