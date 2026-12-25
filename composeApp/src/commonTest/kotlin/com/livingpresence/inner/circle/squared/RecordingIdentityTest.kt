package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.RenditionTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Telling a new concert from an older one at the same address, which may have the same number and title. */
class RecordingIdentityTest {

    private val address = "https://public.example/live/event15/playlist.m3u8?DVR"
    private val rendition = "https://public.example/live/event15_360p/playlist.m3u8?DVR"

    private fun concert(durationMs: Long, isLive: Boolean = false, number: Int = CONCERT, title: String = "Concert") =
        EventInfo(number, isLive, durationMs, title, address)

    private val saturday = concert(4_821_820)
    private val sunday = concert(5_103_100)
    private val sundayLive = concert(1_200_000, isLive = true)

    private fun download(
        event: EventInfo,
        number: Int = event.eventNumber,
        state: DownloadStatus = DownloadStatus.COMPLETED,
    ) = EventDownloadState(number, state, 100f, event.taggedDownloadUrl(RenditionTier.P360), event.title)

    /** A download from before URLs were tagged: only its media says how long it is. */
    private fun untagged(measuredMs: Long, number: Int = CONCERT) =
        EventDownloadState(number, DownloadStatus.COMPLETED, 100f, rendition, "Concert", measuredMs)

    @Test
    fun aDownloadsUrlSaysWhichRecordingItIs() {
        val url = saturday.taggedDownloadUrl(RenditionTier.P360)

        assertEquals("$rendition#recording=4821820", url)
        assertEquals(rendition, RecordingTag.strip(url))
        assertEquals(4_821_820, RecordingTag.lengthIn(url))
        assertEquals(url, RecordingTag.mark(url, 4_821_820), "tagged once")
        assertNull(RecordingTag.lengthIn(rendition))
        assertNull(RecordingTag.lengthIn(RecordingTag.mark(rendition, null)))
    }

    @Test
    fun aDownloadIsFoundForItsOwnConcertOnly() {
        val downloads = listOf(download(saturday))

        assertEquals(downloads.single(), downloads.downloadOf(saturday))
        assertNull(downloads.downloadOf(sunday), "another concert at the address")
        assertNull(downloads.downloadOf(sundayLive), "a live stream is never what was downloaded")
        assertNull(downloads.downloadOf(concert(0)), "a stream that couldn't be asked may be another")
    }

    @Test
    fun aLiveStreamAsLongAsTheDownloadIsStillNotIt() {
        assertNull(listOf(download(saturday)).downloadOf(concert(saturday.durationMs, isLive = true)))
    }

    @Test
    fun aDownloadIsFoundWhereverTheListPutsItsConcert() {
        val downloads = listOf(download(saturday, number = CONCERT + 1))

        assertEquals(CONCERT + 1, downloads.downloadOf(saturday)?.eventNumber)
    }

    @Test
    fun anOlderDownloadIsKnownByTheLengthOfItsMedia() {
        // Its rendition ended a segment before the one the feed asks.
        val downloads = listOf(untagged(measuredMs = saturday.durationMs - 2_002))

        assertEquals(downloads.single(), downloads.downloadOf(saturday))
        assertNull(downloads.downloadOf(sunday))
        assertNull(downloads.downloadOf(sundayLive))
        assertNull(listOf(untagged(measuredMs = 0)).downloadOf(saturday), "not measured yet")
    }

    @Test
    fun aFinishedDownloadComesBeforeAFailedOneOfTheSameConcert() {
        val failed = download(saturday, number = CONCERT, state = DownloadStatus.FAILED)
        val finished = download(saturday, number = CONCERT + 1)

        assertEquals(finished, listOf(failed, finished).downloadOf(saturday))
    }

    @Test
    fun theOfflineGallerysTilesFindTheirDownloads() {
        val downloads = listOf(download(saturday), untagged(5_103_100, CONCERT + 1), untagged(0, CONCERT + 2))

        val tiles = downloads.toOfflineEvents()

        assertEquals(downloads.map { it.eventNumber }, tiles.map { downloads.downloadOf(it)?.eventNumber })
        assertEquals(listOf(4_821_820L, 5_103_100L, 0L), tiles.map { it.durationMs })
    }

    @Test
    fun aFeedEntryPlaysItsOwnDownloadOnly() {
        val downloads = listOf(download(saturday))
        fun played(entry: EventInfo) = downloads.downloadToPlay(address, isListed = true, entry.recordingMs)

        assertEquals(downloads.single(), played(saturday))
        assertNull(played(sunday))
        assertNull(played(sundayLive))
        assertNull(played(concert(0)))
    }

    @Test
    fun aDownloadPickedInTheOfflineGalleryPlaysWhateverItsAddressHolds() {
        val downloads = listOf(download(saturday), untagged(0, CONCERT + 1))

        downloads.toOfflineEvents().forEachIndexed { i, tile ->
            val played = downloads.downloadToPlay(tile.streamUrl, isListed = false, tile.recordingMs)
            assertEquals(downloads[i], played)
        }
        assertNull(downloads.downloadToPlay(address, isListed = false, lengthMs = null))
    }

    @Test
    fun anUnfinishedDownloadIsNotPlayed() {
        val downloads = listOf(download(saturday, state = DownloadStatus.DOWNLOADING))

        assertNull(downloads.downloadToPlay(address, isListed = true, saturday.recordingMs))
    }

    @Test
    fun aNewConcertsDownloadLeavesTheOldOneItsNumber() {
        val old = mapOf(CONCERT to download(saturday))

        assertEquals(CONCERT, emptyMap<Int, EventDownloadState>().numberForDownloading(sunday))
        val number = old.numberForDownloading(sunday)
        assertTrue(number !in old)
        val both = old + (number to download(sunday, number))
        assertEquals(number, both.numberForDownloading(sunday), "the same concert keeps the number it has")
        assertEquals(CONCERT, both.numberForDownloading(saturday))
        assertEquals(2, both.visibleIn(FeedSource.CONCERTS).size, "still the concerts' downloads")
        assertEquals(2, both.values.toOfflineEvents().size)
    }

    @Test
    fun aMembersSecondDownloadStaysTheMembers() {
        val event = EventInfo(15, isLive = false, durationMs = 60_000, streamUrl = address)
        val number = mapOf(15 to download(event)).numberForDownloading(event.copy(durationMs = 90_000))

        assertNotEquals(15, number)
        assertEquals(setOf(number), mapOf(number to download(event, number)).visibleIn(FeedSource.DISCORD).keys)
    }

    @Test
    fun aFailedDownloadGivesItsNumberUp() {
        val failed = mapOf(CONCERT to download(saturday, state = DownloadStatus.FAILED))

        assertEquals(CONCERT, failed.numberForDownloading(sunday))
    }

    @Test
    fun aPictureBelongsToOneRecording() {
        val key = saturday.pictureKey(nowMs = 0)

        assertEquals(key, saturday.copy(eventNumber = CONCERT + 1, title = "Renamed").pictureKey(nowMs = 9_000_000))
        assertEquals(key, listOf(download(saturday)).toOfflineEvents().single().pictureKey(nowMs = 0), "its download's too")
        assertNotEquals(key, sunday.pictureKey(nowMs = 0))
        assertNotEquals(key, sundayLive.pictureKey(nowMs = 0))
        assertFalse(key.any { it == '/' || it == ':' }, "a file name")
    }

    @Test
    fun aPictureOfALiveStreamDoesNotLastUntilTheNextOne() {
        val dayMs = 24L * 60 * 60 * 1000

        assertEquals(sundayLive.pictureKey(nowMs = 0), sundayLive.pictureKey(nowMs = 60_000))
        assertNotEquals(sundayLive.pictureKey(nowMs = 0), sundayLive.pictureKey(nowMs = dayMs))
        assertNotEquals(concert(0).pictureKey(nowMs = 0), concert(0).pictureKey(nowMs = dayMs))
    }

    @Test
    fun aListRefreshedWithNoConnectionKeepsTheLengthsItKnew() {
        val known = KnownRecordings()
        known.fillIn(listOf(saturday))

        val offline = known.fillIn(listOf(concert(0)))

        assertEquals(listOf(saturday), offline)
        assertEquals(listOf(saturday), known.fillIn(listOf(concert(0))), "and at the next refresh")
        assertEquals(0, known.fillIn(listOf(concert(0, title = "Renamed"))).single().durationMs, "maybe another concert")
    }

    @Test
    fun theLengthsItKnewNeverReplaceAnAnswer() {
        val known = KnownRecordings()
        known.fillIn(listOf(saturday))

        assertEquals(listOf(sundayLive), known.fillIn(listOf(sundayLive)))
        assertEquals(0, known.fillIn(listOf(concert(0))).single().durationMs, "live when last asked, so it may be new")
    }

    private companion object {
        const val CONCERT = FeedConfig.CONCERT_EVENT_NUMBER_BASE
    }
}
