package com.livingpresence.inner.circle.squared

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

internal class LivePulseTest {

    private var now = 0L
    private var isLive = true
    private var master = PlaylistReply(HttpStatusCode.OK, MASTER)
    private var media = PlaylistReply(HttpStatusCode.OK, playlist(segments = 10))
    private val asked = mutableListOf<String>()

    private val pulse = LivePulse(
        url = "https://example.test/live/event3/playlist.m3u8?DVR",
        isLive = { isLive },
        clock = { now },
        fetch = { url ->
            asked += url
            if (url.endsWith("playlist.m3u8?DVR")) master else media
        },
    )

    private fun playlist(segments: Int, isOver: Boolean = false) = buildString {
        append("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:5\n")
        repeat(segments) { append("#EXTINF:2.0,\nmedia_w123_$it.ts\n") }
        if (isOver) append("#EXT-X-ENDLIST\n")
    }

    private fun failing(status: HttpStatusCode) = PlaylistReply(status)

    @Test
    fun an_event_that_goes_on_is_served() = runTest {
        assertEquals(StreamAnswer.SERVED, pulse.ask())
        media = PlaylistReply(HttpStatusCode.OK, playlist(segments = 12))
        assertEquals(StreamAnswer.SERVED, pulse.ask())
        assertEquals("https://example.test/live/event3/chunklist_w123.m3u8", asked[1])
    }

    @Test
    fun an_event_that_stops_growing_stands_still_and_after_ten_minutes_is_over() = runTest {
        assertEquals(StreamAnswer.SERVED, pulse.ask())
        now = 5_000 // No new segment yet, which is nothing unusual.
        assertEquals(StreamAnswer.SERVED, pulse.ask())
        now = 10_000
        assertEquals(StreamAnswer.STANDS_STILL, pulse.ask())
        now = 9 * 60_000
        assertEquals(StreamAnswer.STANDS_STILL, pulse.ask())
        now = 10 * 60_000 + 10_000
        assertEquals(StreamAnswer.REFUSED, pulse.ask())
    }

    @Test
    fun after_a_standstill_the_event_has_to_move_before_it_is_served() = runTest {
        pulse.stoodStill()
        assertEquals(StreamAnswer.STANDS_STILL, pulse.ask())
        now = 2_000
        assertEquals(StreamAnswer.STANDS_STILL, pulse.ask())
        now = 4_000
        media = PlaylistReply(HttpStatusCode.OK, playlist(segments = 11))
        assertEquals(StreamAnswer.SERVED, pulse.ask())
        now = 5_000
        assertEquals(StreamAnswer.SERVED, pulse.ask())
    }

    @Test
    fun the_ten_minutes_start_over_once_it_moves() = runTest {
        pulse.ask()
        now = 10_000
        assertEquals(StreamAnswer.STANDS_STILL, pulse.ask())
        now = 9 * 60_000
        media = PlaylistReply(HttpStatusCode.OK, playlist(segments = 11))
        assertEquals(StreamAnswer.SERVED, pulse.ask())
        now = 12 * 60_000
        assertEquals(StreamAnswer.STANDS_STILL, pulse.ask())
    }

    @Test
    fun a_recording_is_served_as_often_as_it_is_asked_for() = runTest {
        isLive = false
        media = PlaylistReply(HttpStatusCode.OK, playlist(segments = 10, isOver = true))
        repeat(3) { assertEquals(StreamAnswer.SERVED, pulse.ask()) }
    }

    @Test
    fun a_recording_that_is_gone_is_refused_and_a_live_event_is_not() = runTest {
        master = failing(HttpStatusCode.NotFound)
        assertEquals(StreamAnswer.BUSY, pulse.ask())
        isLive = false
        assertEquals(StreamAnswer.REFUSED, pulse.ask())
    }

    @Test
    fun a_stream_seen_growing_counts_as_live_whatever_the_player_says() = runTest {
        isLive = false
        pulse.ask()
        master = failing(HttpStatusCode.NotFound)
        assertEquals(StreamAnswer.BUSY, pulse.ask())
    }

    @Test
    fun an_overloaded_server_is_busy_for_a_recording_too() = runTest {
        isLive = false
        for (status in listOf(HttpStatusCode.TooManyRequests, HttpStatusCode.ServiceUnavailable)) {
            master = failing(status)
            assertEquals(StreamAnswer.BUSY, pulse.ask())
        }
    }

    @Test
    fun the_playlist_of_segments_counts_too() = runTest {
        media = failing(HttpStatusCode.ServiceUnavailable)
        assertEquals(StreamAnswer.BUSY, pulse.ask())
        media = PlaylistReply(null)
        assertEquals(StreamAnswer.NONE, pulse.ask())
    }

    @Test
    fun the_edge_counts_the_segments_dropped_from_the_front() {
        assertEquals(15, liveEdgeOf(playlist(segments = 10)))
        assertNull(liveEdgeOf(playlist(segments = 10, isOver = true)))
        assertNull(liveEdgeOf(MASTER))
    }

    @Test
    fun a_dead_connection_counts_as_no_answer() = runTest {
        // On a real clock: virtual time would run the timeout out before the engine answers.
        withContext(Dispatchers.Default) {
            val offline = HttpClient(MockEngine { throw IllegalStateException("offline") })
            assertNull(offline.askForPlaylist("https://example.test/playlist.m3u8").status)

            val silent = HttpClient(MockEngine { awaitCancellation() })
            assertNull(silent.askForPlaylist("https://example.test/playlist.m3u8", 100.milliseconds).status)

            val fine = HttpClient(MockEngine { respond("#EXTM3U") })
            assertEquals("#EXTM3U", fine.askForPlaylist("https://example.test/playlist.m3u8").text)
        }
    }

    private companion object {
        const val MASTER = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720\nchunklist_w123.m3u8\n"
    }
}
