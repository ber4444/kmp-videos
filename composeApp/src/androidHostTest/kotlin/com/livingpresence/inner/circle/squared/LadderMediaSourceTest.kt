package com.livingpresence.inner.circle.squared

import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LadderMediaSourceTest {

    @After
    fun tearDown() = PublishedFeed.clear()

    @Test
    fun aFailedLadderProbeKeepsTheSelectedDownloadedConcertRendition() = runTest {
        val config = MediaKitConfig("https://public.example")
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        val builder = LadderMediaSourceBuilder(ApplicationProvider.getApplicationContext(), config)

        val result = builder.resolveForEvent(
            eventNumber = 15,
            resolver = LadderResolver(client, config),
            fallbackUrl = "https://public.example/live/event15_360p/playlist.m3u8?DVR",
        )

        assertEquals(
            "https://public.example/live/event15_360p/playlist.m3u8?DVR",
            result.mediaItemUri,
        )
        client.close()
    }

    @Test
    fun aDownloadedConcertPlaysFromItsDownloadWhenTheListWasLoadedOnline() = runTest {
        // Issue 209: the concert is keyed by its feed ID, not stream 15, and the
        // player is handed the master URL the online list carried.
        PublishedFeed.publish(listOf(CONCERT))

        val result = resolveOffline(CONCERT.streamUrl, downloads = listOf(completed(CONCERT_ID, CONCERT_DOWNLOAD)))

        assertEquals(CONCERT_DOWNLOAD, result.mediaItemUri)
    }

    @Test
    fun aConcertDownloadedBeforeUrlsWereTaggedStillPlaysFromItsDownload() = runTest {
        PublishedFeed.publish(listOf(CONCERT))
        val download = completed(CONCERT_ID, UNTAGGED).copy(measuredMs = CONCERT.durationMs)

        assertEquals(UNTAGGED, resolveOffline(CONCERT.streamUrl, listOf(download)).mediaItemUri)
    }

    /** Every concert is published at one of the same two addresses. */
    @Test
    fun anotherConcertAtTheAddressIsNotReplacedByTheDownload() = runTest {
        val downloads = listOf(
            completed(CONCERT_ID, CONCERT_DOWNLOAD),
            completed(CONCERT_ID + 1, UNTAGGED).copy(measuredMs = CONCERT.durationMs),
        )
        val next = listOf(
            CONCERT.copy(durationMs = CONCERT.durationMs + 281_280),
            CONCERT.copy(durationMs = 1_200_000, isLive = true),
            CONCERT.copy(durationMs = 0),
        )

        for (entry in next) {
            PublishedFeed.publish(listOf(entry))
            assertEquals(entry.streamUrl, resolveOffline(entry.streamUrl, downloads).mediaItemUri, "$entry")
        }
    }

    /** With a connection too: the address may stream the next concert by now. */
    @Test
    fun aDownloadPickedInTheOfflineGalleryPlaysWithoutAskingItsAddress() = runTest {
        var requests = 0
        for (url in listOf(CONCERT_DOWNLOAD, UNTAGGED)) {
            val result = resolve(url, listOf(completed(CONCERT_ID, url))) { requests++; HttpStatusCode.OK }

            assertEquals(url, result.mediaItemUri)
        }
        assertEquals(0, requests)
    }

    @Test
    fun aDownloadedMemberEventStillPlaysFromItsDownload() = runTest {
        val event = EventInfo(7, isLive = false, durationMs = 60_000, streamUrl = "https://members.example/live/event7/playlist.m3u8?DVR")
        val download = event.taggedDownloadUrl(RenditionTier.P160)
        PublishedFeed.publish(listOf(event))

        val result = resolveOffline(event.streamUrl, listOf(completed(7, download)))

        assertEquals(download, result.mediaItemUri)
    }

    @Test
    fun withNothingDownloadedTheRequestedUrlIsPlayed() = runTest {
        PublishedFeed.publish(listOf(CONCERT))

        assertEquals(CONCERT.streamUrl, resolveOffline(CONCERT.streamUrl, emptyList()).mediaItemUri)
    }

    @Test
    fun aDownloadOfTheSameNumberOnAnotherHostIsNotPlayed() = runTest {
        PublishedFeed.publish(listOf(CONCERT))
        val elsewhere = CONCERT.copy(streamUrl = "https://members.example/live/event15/playlist.m3u8?DVR")
        val downloads = listOf(completed(15, elsewhere.taggedDownloadUrl(RenditionTier.P360)))

        assertEquals(CONCERT.streamUrl, resolveOffline(CONCERT.streamUrl, downloads).mediaItemUri)
    }

    @Test
    fun anUnfinishedDownloadIsNotPlayed() = runTest {
        PublishedFeed.publish(listOf(CONCERT))
        val downloads = listOf(
            completed(CONCERT_ID, CONCERT_DOWNLOAD).copy(state = DownloadStatus.DOWNLOADING, percent = 40f),
        )

        assertEquals(CONCERT.streamUrl, resolveOffline(CONCERT.streamUrl, downloads).mediaItemUri)
    }

    /** A stream with no number is played by its own URL, which an old download is cached under. */
    @Test
    fun anOlderDownloadUnderTheVeryUrlIsNotReadInPlaceOfTheStream() = runTest {
        val url = "https://vod.example/concert/playlist.m3u8"
        val entry = CONCERT.copy(streamUrl = url)
        PublishedFeed.publish(listOf(entry))
        val builder = builder(listOf(completed(CONCERT_ID, url).copy(measuredMs = 60_000)))

        val streamed = builder.resolvePlain(url).mediaItemUri

        assertNotEquals(url, streamed, "the player would find the older recording in the cache")
        assertEquals(url, streamed.substringBefore('#'))
        assertEquals(url, builder.resolvePlain(url, entry.copy(durationMs = 60_000)).mediaItemUri, "its own download")
        assertEquals(url, builder(emptyList()).resolvePlain(url).mediaItemUri)
    }

    private suspend fun resolveOffline(url: String, downloads: List<EventDownloadState>) =
        // Every probe fails, as it does with no connection.
        resolve(url, downloads) { HttpStatusCode.NotFound }

    private suspend fun resolve(
        url: String,
        downloads: List<EventDownloadState>,
        answer: () -> HttpStatusCode,
    ): LadderMediaSourceBuilder.ItemResult {
        val client = HttpClient(MockEngine { respond("", answer()) })
        val resolver = LadderResolver(client, checkNotNull(MediaKitConfig.forStreamUrl(url)))
        return try {
            builder(downloads).resolveForEvent(checkNotNull(parseEventNumber(url)), resolver, fallbackUrl = url)
        } finally {
            client.close()
        }
    }

    private fun builder(downloads: List<EventDownloadState>) =
        LadderMediaSourceBuilder(ApplicationProvider.getApplicationContext(), downloads = { downloads })

    private fun completed(number: Int, streamUrl: String) =
        EventDownloadState(number, DownloadStatus.COMPLETED, percent = 100f, streamUrl = streamUrl)

    private companion object {
        const val CONCERT_ID = FeedConfig.CONCERT_EVENT_NUMBER_BASE + 3
        const val UNTAGGED = "https://public.example/live/event15_360p/playlist.m3u8?DVR"
        const val CONCERT_DOWNLOAD = "$UNTAGGED#recording=4821820"
        val CONCERT = EventInfo(
            eventNumber = FeedConfig.CONCERT_EVENT_NUMBER_BASE,
            isLive = false,
            durationMs = 4_821_820,
            title = "Concert",
            streamUrl = "https://public.example/live/event15/playlist.m3u8?DVR",
        )
    }
}
