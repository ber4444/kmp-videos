package com.livingpresence.inner.circle.squared

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkMeasurementTest {
    private val chunklist = "https://host.test/live/event1_360p/chunklist_w1_DVR.m3u8"
    private val playlist = "#EXTM3U\n#EXTINF:2.0,\nmedia_1.ts\n#EXTINF:2.0,\nmedia_2.ts\n"

    /** Off the test's clock, which skips ahead to the time limit while the mock server answers. */
    private suspend fun HttpClient.measure(): Double = withContext(Dispatchers.Default) { measureLink(chunklist) }

    @Test
    fun itTimesTheLastSegment() = runTest {
        val asked = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            asked += request.url.toString()
            if (request.url.toString() == chunklist) respond(playlist) else respond(ByteArray(140_000))
        })
        assertTrue(client.measure() > 0.0)
        assertEquals(listOf(chunklist, "https://host.test/live/event1_360p/media_2.ts"), asked)
    }

    @Test
    fun aSegmentOrPlaylistTheServerRefusesCountsAsNoLink() = runTest {
        val noPlaylist = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        assertEquals(0.0, noPlaylist.measure())
        val noSegment = HttpClient(MockEngine { request ->
            if (request.url.toString() == chunklist) respond(playlist) else respondError(HttpStatusCode.NotFound)
        })
        assertEquals(0.0, noSegment.measure())
    }

    @Test
    fun anAbsoluteSegmentUrlIsKeptAndAnEmptyPlaylistHasNone() {
        assertEquals("https://other.test/a.ts", "#EXTM3U\nhttps://other.test/a.ts\n".lastSegmentUrl(chunklist))
        assertNull("#EXTM3U\n#EXT-X-ENDLIST\n".lastSegmentUrl(chunklist))
    }
}
