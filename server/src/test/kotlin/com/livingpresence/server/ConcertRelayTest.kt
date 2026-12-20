package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.zip.GZIPInputStream

private const val CONCERTS_URL = "https://lists.example/concerts.txt"
private const val SOURCE = "https://media.example:443"
private const val EVENT_15 = "$CONCERTS_RELAY_PREFIX/live/event15"
private val LONG_PLAYLIST = buildString {
    append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n")
    repeat(500) { append("#EXTINF:10.0,\npart$it.ts\n") }
    append("#EXT-X-ENDLIST\n")
}
private val CHUNKLIST = Regex("""/live/event\d+(_360p)?/chunklist[A-Za-z0-9_]*\.m3u8""")

class ConcertRelayTest {

    private val requested = mutableListOf<String>()

    private val source = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            requested += path
            when {
                request.url.host == "lists.example" -> respond(
                    "$SOURCE/live/event15/playlist.m3u8?DVR Saturday concert\n" +
                        "# a comment\n" +
                        "$SOURCE/live/event17/playlist.m3u8?DVR\n" +
                        "$SOURCE/vod/recital/playlist.m3u8\n",
                )
                path == "/live/event15/playlist.m3u8" -> respond(
                    playlist("chunklist_w1_DVR.m3u8"),
                    headers = headersOf(HttpHeaders.ContentType, "application/vnd.apple.mpegurl"),
                )
                path == "/live/event15_360p/playlist.m3u8" -> respond(
                    playlist("$SOURCE/live/event15_360p/chunklist_w2.m3u8"),
                    headers = headersOf(HttpHeaders.ContentType, "application/vnd.apple.mpegurl"),
                )
                path == "/live/event17/playlist.m3u8" -> respond(playlist("chunklist_w1_DVR.m3u8"))
                path == "/vod/recital/playlist.m3u8" -> respond(playlist("part0.ts"))
                // As long as a recorded concert's: one entry per segment, all alike.
                path == "/vod/recital/chunklist.m3u8" -> respond(
                    LONG_PLAYLIST,
                    headers = headersOf(HttpHeaders.ContentType, "application/vnd.apple.mpegurl"),
                )
                // Like Wowza, which takes any number, or none, and repeats it in the names.
                CHUNKLIST.matches(path) -> respond(
                    playlist(path.substringAfterLast('/').replace("chunklist", "media").replace(".m3u8", "_0.ts")),
                    headers = headersOf(HttpHeaders.ContentType, "application/vnd.apple.mpegurl"),
                )
                path.startsWith("/live/event15/media") || path == "/vod/recital/part0.ts" -> respond(
                    "segment-bytes",
                    if (request.headers[HttpHeaders.Range] != null) HttpStatusCode.PartialContent else HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "video/mp2t"),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        },
    )

    @Test
    fun theListPointsEveryConcertAtThisService() = relayApp {
        val body = client.get(CONCERTS_MANIFEST_PATH).let {
            assertEquals(HttpStatusCode.OK, it.status)
            it.bodyAsText()
        }

        assertEquals(
            listOf(
                "http://localhost$CONCERTS_RELAY_PREFIX/live/event15/playlist.m3u8?DVR Saturday concert",
                "http://localhost$CONCERTS_RELAY_PREFIX/live/event17/playlist.m3u8?DVR",
                "http://localhost$CONCERTS_RELAY_PREFIX/vod/recital/playlist.m3u8",
            ),
            body.lines().filter { it.isNotEmpty() },
        )
        assertFalse(body.contains("media.example"))
        assertFalse(body.contains("lists.example"))
    }

    @Test
    fun theForwardedSchemeIsUsedBehindTheProxy() = relayApp {
        val body = client.get(CONCERTS_MANIFEST_PATH) {
            header("X-Forwarded-Proto", "https")
        }.bodyAsText()

        assertTrue(body.startsWith("https://localhost$CONCERTS_RELAY_PREFIX/"))
    }

    @Test
    fun aListedPlaylistAndItsSegmentsAreServed() = relayApp {
        val playlist = client.get("$EVENT_15/playlist.m3u8?DVR")
        val segment = client.get("$EVENT_15/${segmentName()}")

        assertEquals(HttpStatusCode.OK, playlist.status)
        assertEquals("*", playlist.headers[HttpHeaders.AccessControlAllowOrigin])
        // The source is asked for its own names.
        assertTrue(requested.containsAll(listOf("/live/event15/chunklist_w1_DVR.m3u8", "/live/event15/media_w1_DVR_0.ts")))
        assertEquals("segment-bytes", segment.bodyAsText())
        assertEquals("video/mp2t", segment.headers[HttpHeaders.ContentType])
    }

    @Test
    fun aListedStreamsSiblingRenditionsAreServedForTheAdaptiveLadder() = relayApp {
        val response = client.get("$CONCERTS_RELAY_PREFIX/live/event15_360p/playlist.m3u8?DVR")

        assertEquals(HttpStatusCode.OK, response.status)
        // Absolute source URLs in a playlist come back pointing at this service.
        val chunklist = nameIn(response.bodyAsText())
        assertTrue(chunklist.startsWith("http://localhost$CONCERTS_RELAY_PREFIX/live/event15_360p/chunklist_w"))
        assertFalse(chunklist.contains("media.example"))
        assertEquals(HttpStatusCode.OK, client.get(chunklist.removePrefix("http://localhost")).status)
        assertEquals("/live/event15_360p/chunklist_w2.m3u8", requested.last())
    }

    @Test
    fun namesThisServiceDidNotHandOutAreRefused() = relayApp {
        val issued = segmentName()
        val fromAnotherConcert = nameIn(client.get("$CONCERTS_RELAY_PREFIX/live/event17/playlist.m3u8?DVR").bodyAsText())
        requested.clear()

        val names = listOf(
            // The source serves all of these but the last three.
            "chunklist_w1_DVR.m3u8", "chunklist_w999999999_DVR.m3u8", "chunklist_wabc_DVR.m3u8",
            "chunklist_w_DVR.m3u8", "chunklist_DVR.m3u8", "chunklist_w99999999999999999999999_DVR.m3u8",
            "media_w1_DVR_0.ts", "media_DVR_0.ts", "manifest.mpd",
            issued.uppercase().replace("MEDIA_W", "media_w").replace("_DVR_0.TS", "_DVR_0.ts"),
            issued.replace(Regex("""_w[0-9a-z]"""), "_wz"),
            fromAnotherConcert,
        )
        names.forEach { name ->
            assertEquals(HttpStatusCode.NotFound, client.get("$EVENT_15/$name").status, name)
        }
        assertTrue(requested.isEmpty(), "nothing should be fetched: $requested")
    }

    /** A player holds its playlist for as long as a concert is open, through restarts and on either machine. */
    @Test
    fun namesHandedOutBeforeARestartStillWork() {
        var issued = ""
        relayApp { issued = segmentName() }

        relayApp { assertEquals("segment-bytes", client.get("$EVENT_15/$issued").bodyAsText()) }
    }

    @Test
    fun aSourceThatPutsNoNumberInItsNamesIsServed() = relayApp {
        val name = nameIn(client.get("$CONCERTS_RELAY_PREFIX/vod/recital/playlist.m3u8").bodyAsText())

        assertEquals("part0.ts", name)
        assertEquals("segment-bytes", client.get("$CONCERTS_RELAY_PREFIX/vod/recital/$name").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, client.get("$CONCERTS_RELAY_PREFIX/vod/recital/media_w1_0.ts").status)
    }

    @Test
    fun rangeRequestsArePassedThrough() = relayApp {
        val response = client.get("$EVENT_15/${segmentName()}") {
            header(HttpHeaders.Range, "bytes=0-3")
        }

        assertEquals(HttpStatusCode.PartialContent, response.status)
    }

    @Test
    fun aLongPlaylistIsGzippedForAClientThatAsksForIt() = relayApp {
        val response = client.get("$CONCERTS_RELAY_PREFIX/vod/recital/chunklist.m3u8") {
            header(HttpHeaders.AcceptEncoding, "gzip")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("gzip", response.headers[HttpHeaders.ContentEncoding])
        assertTrue(response.headers.getAll(HttpHeaders.Vary).orEmpty().any { "Accept-Encoding" in it })
        assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin])
        val compressed = response.readRawBytes()
        assertTrue(compressed.size < LONG_PLAYLIST.length / 10, "gzipped to ${compressed.size} bytes")
        assertEquals(LONG_PLAYLIST, GZIPInputStream(compressed.inputStream()).readBytes().decodeToString())
    }

    @Test
    fun aClientThatDoesNotAskForGzipGetsThePlaylistAsBefore() = relayApp {
        listOf(null, "identity").forEach { encoding ->
            val response = client.get("$CONCERTS_RELAY_PREFIX/vod/recital/chunklist.m3u8") {
                encoding?.let { header(HttpHeaders.AcceptEncoding, it) }
            }

            assertNull(response.headers[HttpHeaders.ContentEncoding], "Accept-Encoding: $encoding")
            assertEquals(LONG_PLAYLIST, response.bodyAsText())
        }
    }

    @Test
    fun segmentsAndTheConcertListAreNeverGzipped() = relayApp {
        val name = segmentName()
        val segment = client.get("$EVENT_15/$name") { header(HttpHeaders.AcceptEncoding, "gzip") }
        val range = client.get("$EVENT_15/$name") {
            header(HttpHeaders.AcceptEncoding, "gzip")
            header(HttpHeaders.Range, "bytes=0-3")
        }
        val list = client.get(CONCERTS_MANIFEST_PATH) { header(HttpHeaders.AcceptEncoding, "gzip") }

        assertNull(segment.headers[HttpHeaders.ContentEncoding])
        assertEquals("segment-bytes", segment.bodyAsText())
        assertEquals(HttpStatusCode.PartialContent, range.status)
        assertNull(range.headers[HttpHeaders.ContentEncoding])
        assertNull(list.headers[HttpHeaders.ContentEncoding])
        assertTrue(list.bodyAsText().contains("Saturday concert"))
    }

    @Test
    fun aShortPlaylistIsSentAsIs() = relayApp {
        val response = client.get("$EVENT_15/playlist.m3u8?DVR") { header(HttpHeaders.AcceptEncoding, "gzip") }

        assertNull(response.headers[HttpHeaders.ContentEncoding])
        assertTrue(response.bodyAsText().startsWith("#EXTM3U"))
    }

    @Test
    fun onlyListedConcertsAreServed() = relayApp {
        client.get(CONCERTS_MANIFEST_PATH)
        requested.clear()

        val paths = listOf(
            "$CONCERTS_RELAY_PREFIX/live/event16/playlist.m3u8?DVR",
            "$CONCERTS_RELAY_PREFIX/live/event150/playlist.m3u8?DVR",
            "$CONCERTS_RELAY_PREFIX/vod/other/playlist.m3u8",
            "$CONCERTS_RELAY_PREFIX/vod/recital/sub/playlist.m3u8",
            "$CONCERTS_RELAY_PREFIX/live/event15/..%2F..%2Fplaylist.m3u8",
            "$CONCERTS_RELAY_PREFIX/playlist.m3u8",
        )
        paths.forEach { path ->
            assertEquals(HttpStatusCode.NotFound, client.get(path).status, path)
        }
        assertTrue(requested.isEmpty(), "nothing should be fetched: $requested")
    }

    @Test
    fun withNoListConfiguredConcertsAreUnavailable() = testApplication {
        application {
            module(testConfig(), httpClient = source, concerts = ConcertCatalog(source, manifestUrl = ""))
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, client.get(CONCERTS_MANIFEST_PATH).status)
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("$CONCERTS_RELAY_PREFIX/live/event15/playlist.m3u8?DVR").status,
        )
    }

    @Test
    fun aFailedRefreshKeepsServingTheLastList() = runTest {
        var up = true
        var now = 0L
        val flaky = HttpClient(
            MockEngine { if (up) respond("$SOURCE/live/event15/playlist.m3u8 One") else respond("", HttpStatusCode.BadGateway) },
        )
        val catalog = ConcertCatalog(flaky, CONCERTS_URL, clock = { now })

        assertEquals(1, catalog.concerts()?.size)
        up = false
        now += 10 * 60 * 1000
        assertEquals(1, catalog.concerts()?.size)
    }

    // runBlocking, not runTest: under runTest's virtual time the probe timeout
    // would fire before the mock source answers, and every concert would be kept.
    @Test
    fun aConcertWhoseRecordingIsGoneIsLeftOutOfTheList() = runBlocking<Unit> {
        val catalog = ConcertCatalog(withSource(HttpStatusCode.NotFound), CONCERTS_URL)

        assertEquals(listOf("Kept"), catalog.concerts()?.map { it.title })
    }

    @Test
    fun aConcertIsKeptWhenItsSourceFailsAnyOtherWay() = runBlocking<Unit> {
        listOf(HttpStatusCode.BadGateway, HttpStatusCode.ServiceUnavailable, HttpStatusCode.Forbidden).forEach { status ->
            val catalog = ConcertCatalog(withSource(status), CONCERTS_URL)

            assertEquals(listOf("Gone", "Kept"), catalog.concerts()?.map { it.title }, status.toString())
        }
        val unreachable = HttpClient(
            MockEngine { request ->
                if (request.url.host == "lists.example") {
                    respond("$SOURCE/vod/gone/playlist.m3u8 Gone")
                } else {
                    throw java.io.IOException("connection refused")
                }
            },
        )
        assertEquals(listOf("Gone"), ConcertCatalog(unreachable, CONCERTS_URL).concerts()?.map { it.title })
    }

    /** Lists two concerts; the first one's playlist answers [goneStatus], the second's plays. */
    private fun withSource(goneStatus: HttpStatusCode) = HttpClient(
        MockEngine { request ->
            when {
                request.url.host == "lists.example" -> respond(
                    "$SOURCE/vod/gone/playlist.m3u8 Gone\n$SOURCE/vod/kept/playlist.m3u8 Kept\n",
                )
                request.url.encodedPath == "/vod/gone/playlist.m3u8" -> respond("", goneStatus)
                else -> respond(playlist("part0.ts"))
            }
        },
    )

    private fun relayApp(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            module(testConfig(), httpClient = source, concerts = ConcertCatalog(source, CONCERTS_URL))
        }
        block()
    }

    /** The first segment's name, found as a player finds it: through both playlists. */
    private suspend fun ApplicationTestBuilder.segmentName(): String {
        val chunklist = nameIn(client.get("$EVENT_15/playlist.m3u8?DVR").bodyAsText())
        return nameIn(client.get("$EVENT_15/$chunklist").bodyAsText())
    }

    private fun nameIn(playlist: String) = playlist.lines().first { it.isNotEmpty() && !it.startsWith("#") }

    private fun playlist(uri: String) = "#EXTM3U\n#EXT-X-VERSION:3\n$uri\n"
}
