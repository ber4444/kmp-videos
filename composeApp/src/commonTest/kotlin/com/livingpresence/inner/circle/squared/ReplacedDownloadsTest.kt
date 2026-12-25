package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventCatalog
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/** A new video at an address replaces the download of the one before, and nothing else does. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReplacedDownloadsTest {

    private val concert = EventInfo(
        eventNumber = FeedConfig.CONCERT_EVENT_NUMBER_BASE,
        isLive = false,
        durationMs = HOUR,
        title = "Concert",
        streamUrl = "https://public.example/live/event15/playlist.m3u8?DVR",
    )
    private val memberEvent = concert.copy(
        eventNumber = 7, title = "Event 7", streamUrl = "https://members.example/live/event7/playlist.m3u8?DVR",
    )
    private val memberExtra = concert.copy(
        eventNumber = ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE,
        title = "Talk",
        streamUrl = "https://members.example/vod/talk/playlist.m3u8?DVR",
    )

    private fun download(event: EventInfo, number: Int = event.eventNumber, state: DownloadStatus = DownloadStatus.COMPLETED) =
        EventDownloadState(number, state, 100f, event.taggedDownloadUrl(RenditionTier.P360), event.title)

    /** From before a download's URL said which recording it holds. */
    private fun untagged(event: EventInfo, measuredMs: Long) =
        EventDownloadState(event.eventNumber, DownloadStatus.COMPLETED, 100f, event.downloadUrl(RenditionTier.P360), event.title, measuredMs)

    @Test
    fun aNewVideoAtTheAddressReplacesTheDownloadInEveryFeed() {
        for (event in listOf(concert, memberEvent, memberExtra)) {
            val new = event.copy(durationMs = event.durationMs + 10 * MINUTE)

            assertEquals(listOf(download(event)), listOf(download(event)).replacedBy(listOf(new)), event.title)
            assertEquals(listOf(download(new)), listOf(download(new)).replacedBy(listOf(event)), "a shorter one too")
            val old = untagged(event, event.durationMs)
            assertEquals(listOf(old), listOf(old).replacedBy(listOf(new)), "one from before the tag")
        }
    }

    @Test
    fun theSameVideoNeverReplacesItsDownload() {
        for (event in listOf(concert, memberEvent, memberExtra)) {
            val renamedAndMoved = event.copy(eventNumber = event.eventNumber + 1, title = "Renamed")
            for (kept in listOf(download(event), untagged(event, event.durationMs - 2_002), untagged(event, event.durationMs - 20_000))) {
                assertNoneReplaced(kept, listOf(event))
                assertNoneReplaced(kept, listOf(renamedAndMoved))
            }
        }
    }

    @Test
    fun onlyAFinishedRecordingIsProof() {
        for (event in listOf(concert, memberEvent, memberExtra)) {
            assertNoneReplaced(download(event), listOf(event.copy(durationMs = 0)))
            assertNoneReplaced(download(event), listOf(event.copy(durationMs = 10 * MINUTE, isLive = true)))
            assertNoneReplaced(download(event), emptyList())
        }
    }

    @Test
    fun aDownloadOfUnknownLengthStays() {
        assertNoneReplaced(untagged(concert, measuredMs = 0), listOf(concert))
        assertNoneReplaced(download(concert.copy(durationMs = 0)), listOf(concert))
    }

    @Test
    fun anotherAddressSaysNothing() {
        val next = concert.copy(durationMs = 2 * HOUR, streamUrl = "https://public.example/live/event16/playlist.m3u8?DVR")
        assertNoneReplaced(download(concert), listOf(next))
        assertNoneReplaced(download(memberEvent), listOf(memberEvent.copy(durationMs = 2 * HOUR, streamUrl = "https://public.example/live/event7/playlist.m3u8?DVR")))
    }

    /** A numbered event may also be on the manifest, which may have been asked a moment apart. */
    @Test
    fun aDownloadThatOneEntryStillMeansStays() {
        assertNoneReplaced(download(memberEvent), listOf(memberEvent.copy(eventNumber = 10_003, durationMs = 2 * HOUR), memberEvent))
    }

    /** Half of the old file and half of the new one would come out of it. */
    @Test
    fun anUnfinishedDownloadOfTheOldVideoIsReplacedToo() {
        val new = concert.copy(durationMs = 2 * HOUR)
        for (state in listOf(DownloadStatus.DOWNLOADING, DownloadStatus.WAITING, DownloadStatus.QUEUED, DownloadStatus.FAILED)) {
            assertEquals(1, listOf(download(concert, state = state)).replacedBy(listOf(new)).size, "$state")
        }
        assertNoneReplaced(download(concert, state = DownloadStatus.REMOVING), listOf(new))
    }

    @Test
    fun aVideoOfNearlyTheSameLengthReplacesTheDownloadOnceItIsDownloadedItself() {
        val new = concert.copy(durationMs = concert.durationMs + 30_000)
        val old = download(concert)
        assertNoneReplaced(old, listOf(new))

        val both = listOf(old, download(new, number = concert.eventNumber + 100_000))

        assertEquals(listOf(old), both.replacedBy(listOf(new)))
        assertEquals(emptyList(), listOf(old, both[1].copy(state = DownloadStatus.FAILED)).replacedBy(listOf(new)))
    }

    /** The way from the server's answer to the file, for a numbered event and for a manifest's. */
    @Test
    fun whatTheServerAnswersDecides() = runTest {
        val finished = playlist(segments = 1800, ended = true)
        for (event in listOf(memberEvent, memberExtra)) {
            suspend fun replaced(answer: () -> Pair<HttpStatusCode, String>) =
                listOf(download(event)).replacedBy(load(event, answer))

            assertTrue(replaced { HttpStatusCode.OK to finished }.isEmpty(), "unchanged")
            assertTrue(replaced { HttpStatusCode.OK to finished.take(finished.length / 2) }.isEmpty(), "cut off on the way")
            assertTrue(replaced { HttpStatusCode.OK to playlist(segments = 30, ended = false) }.isEmpty(), "live")
            assertTrue(replaced { HttpStatusCode.OK to "" }.isEmpty(), "an empty answer")
            assertTrue(replaced { HttpStatusCode.InternalServerError to "" }.isEmpty(), "a failing server")
            assertTrue(replaced { HttpStatusCode.NotFound to "" }.isEmpty(), "nothing there")
            assertTrue(replaced { throw RuntimeException("offline") }.isEmpty(), "no connection")
            assertEquals(1, replaced { HttpStatusCode.OK to playlist(segments = 2400, ended = true) }.size, "a new video")
        }
    }

    @Test
    fun theOldDownloadIsRemovedAsSoonAsTheFeedShowsTheNewVideo() = runTest {
        val controller = FakeDownloads(download(concert), download(memberEvent))
        val feed = MutableStateFlow(emptyList<EventInfo>())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.removeReplaced(feed, MutableStateFlow(null)) }

        feed.value = listOf(concert)
        feed.value = listOf(concert.copy(isLive = true, durationMs = MINUTE))
        assertEquals(emptyList(), controller.removed)

        feed.value = listOf(concert.copy(durationMs = 2 * HOUR))

        assertEquals(listOf(concert.eventNumber), controller.removed)
        assertEquals(setOf(memberEvent.eventNumber), controller.states.value.keys)
    }

    @Test
    fun theNewVideoIsNotDownloadedByItself() = runTest {
        val controller = FakeDownloads(download(concert))
        val feed = MutableStateFlow(listOf(concert.copy(durationMs = 2 * HOUR)))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.removeReplaced(feed, MutableStateFlow(null)) }

        assertEquals(listOf(concert.eventNumber), controller.removed)
        assertEquals(emptyList(), controller.enqueued)
    }

    @Test
    fun aDownloadIsNotTakenAwayWhileItPlays() = runTest {
        val controller = FakeDownloads(download(concert))
        val playing = MutableStateFlow<String?>(download(concert).streamUrl)
        val feed = MutableStateFlow(listOf(concert.copy(durationMs = 2 * HOUR)))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.removeReplaced(feed, playing) }
        assertEquals(emptyList(), controller.removed)

        playing.value = null

        assertEquals(listOf(concert.eventNumber), controller.removed)
    }

    /** iOS measures an old download only once the app runs, which may be after the feed has loaded. */
    @Test
    fun aDownloadMeasuredAfterTheFeedLoadedIsRemovedToo() = runTest {
        val controller = FakeDownloads(untagged(concert, measuredMs = 0))
        val feed = MutableStateFlow(listOf(concert.copy(durationMs = 2 * HOUR)))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.removeReplaced(feed, MutableStateFlow(null)) }
        assertEquals(emptyList(), controller.removed)

        controller.states.value = mapOf(concert.eventNumber to untagged(concert, measuredMs = HOUR))

        assertEquals(listOf(concert.eventNumber), controller.removed)
    }

    private fun assertNoneReplaced(download: EventDownloadState, events: List<EventInfo>) =
        assertEquals(emptyList(), listOf(download).replacedBy(events), "$download by $events")

    private fun playlist(segments: Int, ended: Boolean) = buildString {
        append("#EXTM3U\n#EXT-X-TARGETDURATION:3\n")
        repeat(segments) { append("#EXTINF:2.0,\nmedia_$it.ts\n") }
        if (ended) append("#EXT-X-ENDLIST\n")
    }

    /** [event] as the feed it belongs to loads it, when its playlist gets [answer]. */
    private suspend fun load(event: EventInfo, answer: () -> Pair<HttpStatusCode, String>): List<EventInfo> {
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                when {
                    url.endsWith("list.txt") -> respond("${event.streamUrl} ${event.title}\n")
                    url == event.streamUrl -> respond("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nchunklist.m3u8\n")
                    url.endsWith("/chunklist.m3u8") -> answer().let { (status, body) -> respond(body, status) }
                    else -> respond("", HttpStatusCode.NotFound)
                }
            },
        )
        return try {
            if (MediaKitConfig.eventNumberIn(event.streamUrl) != null) {
                EventCatalog(client, checkNotNull(MediaKitConfig.forStreamUrl(event.streamUrl)), retryBackoff = Duration.ZERO).loadEvents()
            } else {
                ExtraVideoCatalog(client, "https://members.example/list.txt", retryBackoff = Duration.ZERO).loadExtras()
            }
        } finally {
            client.close()
        }
    }

    private class FakeDownloads(vararg downloads: EventDownloadState) : DownloadController {
        val removed = mutableListOf<Int>()
        val enqueued = mutableListOf<EventInfo>()
        override val isSupported = true
        override val states = MutableStateFlow(downloads.associateBy { it.eventNumber })
        override fun enqueue(event: EventInfo, tier: DownloadQuality) {
            enqueued += event
        }
        override fun remove(eventNumber: Int) {
            removed += eventNumber
            states.update { it - eventNumber }
        }
        override fun refresh() = Unit
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
