package com.livingpresence.inner.circle.squared

import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LadderMediaSourceTest {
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
        val result = resolveOffline(
            eventNumber = 15,
            fallbackUrl = "https://public.example/live/event15/playlist.m3u8?DVR",
            downloads = mapOf(CONCERT_ID to completed(CONCERT_ID, CONCERT_DOWNLOAD)),
        )

        assertEquals(CONCERT_DOWNLOAD, result.mediaItemUri)
    }

    @Test
    fun aDownloadedMemberEventStillPlaysFromItsDownload() = runTest {
        val download = "https://members.example/live/event7_160p/playlist.m3u8?DVR"

        val result = resolveOffline(
            eventNumber = 7,
            fallbackUrl = "https://members.example/live/event7/playlist.m3u8?DVR",
            downloads = mapOf(7 to completed(7, download)),
            host = "https://members.example",
        )

        assertEquals(download, result.mediaItemUri)
    }

    @Test
    fun withNothingDownloadedTheRequestedUrlIsPlayed() = runTest {
        val url = "https://public.example/live/event15/playlist.m3u8?DVR"

        val result = resolveOffline(eventNumber = 15, fallbackUrl = url, downloads = emptyMap())

        assertEquals(url, result.mediaItemUri)
    }

    @Test
    fun aDownloadOfTheSameNumberOnAnotherHostIsNotPlayed() {
        val downloads = mapOf(15 to completed(15, "https://members.example/live/event15_360p/playlist.m3u8?DVR"))

        assertNull(
            downloadedRenditionFor(15, "https://public.example/live/event15/playlist.m3u8?DVR", downloads),
        )
    }

    @Test
    fun anUnfinishedDownloadIsNotPlayed() {
        val downloads = mapOf(
            CONCERT_ID to completed(CONCERT_ID, CONCERT_DOWNLOAD)
                .copy(state = DownloadCenter.DownloadState.DOWNLOADING, percent = 40f),
        )

        assertNull(
            downloadedRenditionFor(15, "https://public.example/live/event15/playlist.m3u8?DVR", downloads),
        )
    }

    @Test
    fun theDownloadKeyedByTheStreamNumberComesFirst() {
        val own = "https://public.example/live/event15_160p/playlist.m3u8?DVR"
        val downloads = mapOf(
            CONCERT_ID to completed(CONCERT_ID, CONCERT_DOWNLOAD),
            15 to completed(15, own),
        )

        assertEquals(
            own,
            downloadedRenditionFor(15, "https://public.example/live/event15/playlist.m3u8?DVR", downloads),
        )
    }

    private suspend fun resolveOffline(
        eventNumber: Int,
        fallbackUrl: String,
        downloads: Map<Int, DownloadCenter.EventDownloadState>,
        host: String = "https://public.example",
    ): LadderMediaSourceBuilder.ItemResult {
        val config = MediaKitConfig(host)
        // Every probe fails, as it does with no connection.
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        val builder = LadderMediaSourceBuilder(
            ApplicationProvider.getApplicationContext(),
            config,
            downloads = { downloads },
        )
        return try {
            builder.resolveForEvent(eventNumber, LadderResolver(client, config), fallbackUrl = fallbackUrl)
        } finally {
            client.close()
        }
    }

    private fun completed(feedId: Int, streamUrl: String) = DownloadCenter.EventDownloadState(
        eventNumber = feedId,
        state = DownloadCenter.DownloadState.COMPLETED,
        percent = 100f,
        streamUrl = streamUrl,
    )

    private companion object {
        const val CONCERT_ID = FeedConfig.CONCERT_EVENT_NUMBER_BASE + 3
        const val CONCERT_DOWNLOAD = "https://public.example/live/event15_360p/playlist.m3u8?DVR"
    }
}
