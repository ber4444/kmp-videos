package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class NowPlayingTest {

    private val item = EngineItem("https://streams.example/16.m3u8", "Spring concert", eventNumber = 16)
    private val recording =
        EngineState(item, isPlaying = true, positionMs = 60_000, durationMs = 3_600_000)
    private val live = EngineState(item, isPlaying = true, positionMs = 60_000, isLive = true)

    private class Transport : PlayerTransport {
        val calls = mutableListOf<String>()
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun seekTo(positionMs: Long) { calls += "seek $positionMs" }
    }

    private fun EngineState.after(command: RemoteCommand, positionMs: Long? = null): List<String> =
        Transport().also { perform(command, it, positionMs) }.calls

    @Test
    fun aRecordingShowsWhereItIs() {
        assertEquals(
            NowPlayingEntry("Spring concert", isLive = false, durationMs = 3_600_000, elapsedMs = 60_000, rate = 1.0),
            recording.nowPlaying(),
        )
    }

    @Test
    fun aLiveEventShowsNoLengthOrPosition() {
        assertEquals(
            NowPlayingEntry("Spring concert", isLive = true, durationMs = null, elapsedMs = null, rate = 1.0),
            live.nowPlaying(),
        )
    }

    @Test
    fun nothingLoadedShowsNothing() = assertNull(EngineState().nowPlaying())

    @Test
    fun theSystemsClockStandsStillInAStallAndWhilePaused() {
        assertEquals(0.0, recording.copy(isWaiting = true).nowPlaying()?.rate)
        assertEquals(0.0, recording.copy(isPlaying = false).nowPlaying()?.rate)
    }

    @Test
    fun positionsTheSystemCountsItselfAreNotPublished() {
        val before = recording.nowPlaying()
        val after = recording.copy(positionMs = 70_000).nowPlaying()
        assertFalse(before.isOutdatedBy(after, sinceMs = 10_000))
        assertTrue(before.isOutdatedBy(after, sinceMs = 0), "a seek is news")
        val paused = recording.copy(isPlaying = false).nowPlaying()
        assertFalse(paused.isOutdatedBy(paused, sinceMs = 600_000), "a paused clock stands still")
    }

    @Test
    fun anythingElseThatChangesIsPublished() {
        val before = recording.nowPlaying()
        assertTrue(before.isOutdatedBy(recording.copy(isPlaying = false).nowPlaying(), sinceMs = 0))
        assertTrue(before.isOutdatedBy(recording.copy(durationMs = 3_602_000).nowPlaying(), sinceMs = 0))
        assertTrue(before.isOutdatedBy(null, sinceMs = 0))
        assertTrue(null.isOutdatedBy(before, sinceMs = 0))
        assertFalse(null.isOutdatedBy(null, sinceMs = 0))
    }

    @Test
    fun onlyARecordingCanBeSeekedAndSkipped() {
        val always = setOf(RemoteCommand.PLAY, RemoteCommand.PAUSE, RemoteCommand.TOGGLE)
        assertEquals(RemoteCommand.entries.toSet(), recording.enabledCommands())
        assertEquals(always, live.enabledCommands())
        assertEquals(always, EngineState(item).enabledCommands(), "the length isn't known yet")
        assertEquals(emptySet(), EngineState().enabledCommands())
    }

    @Test
    fun playAndPauseReachThePlayer() {
        assertEquals(listOf("play"), recording.after(RemoteCommand.PLAY))
        assertEquals(listOf("pause"), live.after(RemoteCommand.PAUSE))
        assertEquals(listOf("pause"), recording.after(RemoteCommand.TOGGLE))
        assertEquals(listOf("play"), recording.copy(isPlaying = false).after(RemoteCommand.TOGGLE))
    }

    @Test
    fun skipsStayWithinTheRecording() {
        assertEquals(listOf("seek 75000"), recording.after(RemoteCommand.SKIP_FORWARD))
        assertEquals(listOf("seek 45000"), recording.after(RemoteCommand.SKIP_BACKWARD))
        assertEquals(listOf("seek 0"), recording.copy(positionMs = 4_000).after(RemoteCommand.SKIP_BACKWARD))
        assertEquals(listOf("seek 3600000"), recording.copy(positionMs = 3_599_000).after(RemoteCommand.SKIP_FORWARD))
        assertEquals(listOf("seek 1200000"), recording.after(RemoteCommand.SEEK, positionMs = 1_200_000))
    }

    @Test
    fun aCommandThatIsNotAvailableIsRefused() {
        val transport = Transport()
        assertFalse(live.perform(RemoteCommand.SKIP_BACKWARD, transport))
        assertFalse(live.perform(RemoteCommand.SEEK, transport, positionMs = 0))
        assertFalse(EngineState().perform(RemoteCommand.PLAY, transport))
        assertFalse(recording.perform(RemoteCommand.SEEK, transport), "a seek without a target")
        assertEquals(emptyList(), transport.calls)
    }

    @Test
    fun aStreamWithoutATitleIsNamedAfterItsEvent() {
        assertEquals("Event 16", titleFor("https://streams.example/live/event16/playlist.m3u8?DVR"))
        assertEquals(APP_DISPLAY_NAME, titleFor("https://streams.example/concert.m3u8"))
    }
}
