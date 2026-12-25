package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SavedDownloadsTest {

    private val concert = SavedDownload(
        eventNumber = 1_000_000,
        streamUrl = "https://public.example/live/event15_360p/playlist.m3u8?DVR",
        relativePath = "Library/com.apple.UserManagedAssets.X/Concert_1.movpkg",
    )
    private val extra = SavedDownload(
        eventNumber = 10_000,
        streamUrl = "https://vod.example/concert/playlist.m3u8",
        relativePath = "Library/com.apple.UserManagedAssets.X/Extra_1.movpkg",
    )

    @Test
    fun savedDownloadsSurviveARoundTrip() {
        val downloads = listOf(concert, extra)

        assertEquals(downloads, SavedDownloads.decode(SavedDownloads.encode(downloads)))
    }

    @Test
    fun missingOrCorruptDataReadsAsNoDownloads() {
        assertEquals(emptyList(), SavedDownloads.decode(null))
        assertEquals(emptyList(), SavedDownloads.decode("not json"))
    }

    @Test
    fun aDownloadSavedBeforeItWasMeasuredIsStillRead() {
        val saved = """[{"event_number":1000000,"stream_url":"${concert.streamUrl}","relative_path":"${concert.relativePath}"}]"""

        assertEquals(listOf(concert), SavedDownloads.decode(saved))
    }

    @Test
    fun anotherStreamNumberOrHostDoesNotMatch() {
        assertFalse(
            SavedDownloads.sameStream("https://public.example/live/event1/playlist.m3u8?DVR", concert.streamUrl),
        )
        assertFalse(
            SavedDownloads.sameStream("https://other.example/live/event15/playlist.m3u8?DVR", concert.streamUrl),
        )
    }

    @Test
    fun renditionsOfOneStreamAreTheSameStream() {
        assertTrue(
            SavedDownloads.sameStream(
                "https://public.example/live/event15_360p/playlist.m3u8?DVR",
                "https://public.example/live/event15/playlist.m3u8?DVR",
            ),
        )
        assertFalse(
            SavedDownloads.sameStream(
                "https://public.example/live/event15_360p/playlist.m3u8?DVR",
                "https://public.example/live/event16/playlist.m3u8?DVR",
            ),
        )
    }

    @Test
    fun aManifestPlaylistMatchesOnlyItsOwnUrl() {
        assertTrue(SavedDownloads.sameStream(extra.streamUrl, extra.streamUrl))
        assertTrue(SavedDownloads.sameStream(RecordingTag.mark(extra.streamUrl, 60_000), extra.streamUrl))
        assertFalse(SavedDownloads.sameStream("https://vod.example/other/playlist.m3u8", extra.streamUrl))
    }

    @Test
    fun progressIsAPercentageOfTheExpectedDuration() {
        assertEquals(0f, downloadPercent(emptyList(), 120.0))
        assertEquals(50f, downloadPercent(listOf(30.0, 30.0), 120.0))
        assertEquals(100f, downloadPercent(listOf(200.0), 120.0))
        assertEquals(0f, downloadPercent(listOf(30.0), Double.NaN))
    }

    @Test
    fun aTaskTagCarriesTheFeedIdUrlAndTitleThroughARelaunch() {
        val tag = DownloadTaskTag.of(1_000_000, concert.streamUrl, "Trio, Saturday November 21")

        assertEquals(
            DownloadTaskTag.Tag(1_000_000, concert.streamUrl, "Trio, Saturday November 21"),
            DownloadTaskTag.parse(tag),
        )
    }

    @Test
    fun aTagWithOnlyAnIdStillYieldsTheId() {
        assertEquals(DownloadTaskTag.Tag(12, null, ""), DownloadTaskTag.parse("12"))
        assertEquals(DownloadTaskTag.Tag(12, "https://x/p.m3u8", ""), DownloadTaskTag.parse("12 https://x/p.m3u8"))
        assertNull(DownloadTaskTag.parse(null))
        assertNull(DownloadTaskTag.parse("not-a-number https://x"))
    }
}
