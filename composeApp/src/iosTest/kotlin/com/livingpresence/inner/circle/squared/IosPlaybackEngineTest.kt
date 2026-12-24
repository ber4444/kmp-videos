@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Who owns playback and for how long. The streams never load: port 1 refuses connections. */
internal class IosPlaybackEngineTest {

    private val engine = IosPlaybackEngine
    private val url = "http://127.0.0.1:1/a.m3u8"
    private val other = "http://127.0.0.1:1/b.m3u8"

    @AfterTest
    fun tearDown() {
        engine.stop()
        PublishedFeed.clear()
        LastPlayedEvent().eventNumber = null
    }

    @Test
    fun theScreenPlaysAndIsNamedAfterItsFeedEntry() {
        PublishedFeed.publish(listOf(EventInfo(7, isLive = false, durationMs = 0, title = "Spring concert", streamUrl = url)))
        engine.open(url)
        assertEquals(EngineItem(url, "Spring concert", 7), engine.state.value.item)
        assertEquals(7, LastPlayedEvent().eventNumber)
    }

    @Test
    fun aPauseFromOutsideTheScreenReachesIt() {
        val playback = engine.open(url)
        engine.play()
        assertTrue(playback.isPlaying)
        engine.pause()
        assertFalse(playback.isPlaying)
        assertFalse(engine.state.value.isPlaying)
        assertEquals(0f, playback.bridge.rate())
    }

    @Test
    fun aSeekFromOutsideTheScreenMovesIt() {
        val playback = engine.open(url)
        engine.seekTo(1_200_000)
        assertEquals(1_200_000, playback.positionMs)
        assertEquals(1_200_000, engine.state.value.positionMs)
    }

    @Test
    fun playbackEndsWithItsScreen() {
        val playback = engine.open(url)
        playback.attachScreen()
        engine.release(playback)
        assertTrue(playback.isStopped)
        assertEquals(EngineState(), engine.state.value)
    }

    @Test
    fun aScreenFadingOutDoesNotEndTheNextOneOfTheSameStream() {
        val first = engine.open(url).also { it.attachScreen() }
        val second = engine.open(url).also { it.attachScreen() }
        assertSame(first, second)
        engine.release(first)
        assertFalse(second.isStopped)
        engine.release(second)
        assertTrue(second.isStopped)
    }

    @Test
    fun aScreenFadingOutDoesNotEndADifferentStream() {
        val first = engine.open(url).also { it.attachScreen() }
        val second = engine.open(other).also { it.attachScreen() }
        assertNotSame(first, second)
        assertTrue(first.isStopped, "one stream at a time")
        engine.release(first)
        assertFalse(second.isStopped)
        assertEquals(other, engine.state.value.item?.url)
    }

    @Test
    fun theScreenTakesOverWhatACarStarted() {
        engine.play(EngineItem(url, "Spring concert", 7), wantVideo = false)
        engine.open(url)
        assertEquals("Spring concert", engine.state.value.item?.title)
    }

    @Test
    fun aStoppedPlaybackStaysStopped() {
        val playback = engine.open(url)
        engine.stop()
        playback.play()
        assertFalse(playback.isPlaying)
        assertEquals(EngineState(), engine.state.value)
    }
}
