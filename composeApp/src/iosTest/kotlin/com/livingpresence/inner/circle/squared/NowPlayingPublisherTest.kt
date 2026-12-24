@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.livingpresence.inner.circle.squared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyIsLiveStream
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommandCenter
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What reaches the system's own objects. The rules are in `NowPlayingTest`. */
internal class NowPlayingPublisherTest {

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val state = MutableStateFlow(EngineState())
    private val info get() = MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo
    private val commands = MPRemoteCommandCenter.sharedCommandCenter()

    private val recording = EngineState(
        EngineItem("https://streams.example/16.m3u8", "Spring concert", 16),
        isPlaying = true,
        positionMs = 60_000,
        durationMs = 3_600_000,
    )

    init {
        val transport = object : PlayerTransport {
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
        }
        NowPlayingPublisher(state, transport, scope, loadArtwork = { null }).start()
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = null
    }

    @Test
    fun aRecordingIsShownWithItsLengthAndPosition() {
        state.value = recording
        assertEquals("Spring concert", info?.get(MPMediaItemPropertyTitle))
        assertEquals("Apollo Videos", info?.get(MPMediaItemPropertyArtist))
        assertEquals(3600.0, info?.get(MPMediaItemPropertyPlaybackDuration))
        assertEquals(60.0, info?.get(MPNowPlayingInfoPropertyElapsedPlaybackTime))
        assertEquals(1.0, info?.get(MPNowPlayingInfoPropertyPlaybackRate))
        assertTrue(commands.changePlaybackPositionCommand.enabled)
        assertTrue(commands.skipForwardCommand.enabled)
        assertEquals(listOf<Any?>(15L), commands.skipForwardCommand.preferredIntervals.map { (it as Number).toLong() })
    }

    @Test
    fun aLiveEventIsMarkedLiveAndCannotBeSeeked() {
        state.value = recording.copy(isLive = true, durationMs = 0)
        assertEquals(true, info?.get(MPNowPlayingInfoPropertyIsLiveStream))
        assertNull(info?.get(MPMediaItemPropertyPlaybackDuration))
        assertTrue(commands.playCommand.enabled)
        assertFalse(commands.changePlaybackPositionCommand.enabled)
        assertFalse(commands.skipBackwardCommand.enabled)
    }

    @Test
    fun closingThePlayerClearsTheLockScreen() {
        state.value = recording
        state.value = EngineState()
        assertNull(info)
        assertFalse(commands.playCommand.enabled)
    }
}
