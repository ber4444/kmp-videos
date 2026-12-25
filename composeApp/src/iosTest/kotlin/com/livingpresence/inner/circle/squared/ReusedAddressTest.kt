@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.RenditionTier
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSUserDefaults
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * What plays at an address with a finished download of an older concert. The packages are
 * empty folders: which one is picked is decided before anything opens it.
 */
internal class ReusedAddressTest {

    private val engine = IosPlaybackEngine
    private val address = "http://127.0.0.1:1/live/event15/playlist.m3u8?DVR"
    private val saturday =
        EventInfo(FeedConfig.CONCERT_EVENT_NUMBER_BASE, isLive = false, durationMs = 4_821_820, title = "Concert", streamUrl = address)
    private val sundayLive = saturday.copy(isLive = true, durationMs = 1_200_000)
    private val folder = "tmp/reused-address-test"

    private val tagged = SavedDownload(
        saturday.eventNumber, saturday.taggedDownloadUrl(RenditionTier.P360), "$folder/tagged.movpkg", saturday.title,
    )
    /** From before a download's URL said which recording it holds. */
    private val untagged = SavedDownload(
        saturday.eventNumber + 1, RecordingTag.strip(tagged.streamUrl), "$folder/untagged.movpkg", "Older concert", measuredMs = 3_600_000,
    )

    @BeforeTest
    fun setUp() {
        for (download in listOf(tagged, untagged)) {
            NSFileManager.defaultManager.createDirectoryAtPath(
                "${NSHomeDirectory()}/${download.relativePath}", withIntermediateDirectories = true, attributes = null, error = null,
            )
        }
        save(tagged, untagged)
    }

    @AfterTest
    fun tearDown() {
        engine.stop()
        PublishedFeed.clear()
        LastPlayedEvent().eventNumber = null
        save()
        NSFileManager.defaultManager.removeItemAtPath("${NSHomeDirectory()}/$folder", error = null)
    }

    private fun save(vararg downloads: SavedDownload) {
        NSUserDefaults.standardUserDefaults.setObject(SavedDownloads.encode(downloads.toList()), forKey = "com.livingpresence.downloads.saved.v1")
        IOSDownloads.refresh()
    }

    private fun playedWith(entry: EventInfo): String? {
        PublishedFeed.publish(listOf(entry))
        return engine.open(entry.streamUrl).localFile?.lastPathComponent
    }

    @Test
    fun aNewConcertIsStreamedAndNotReplacedByTheDownload() {
        assertNull(playedWith(sundayLive))
        engine.stop()
        assertNull(playedWith(saturday.copy(durationMs = 5_103_100)))
        engine.stop()
        assertNull(playedWith(saturday.copy(durationMs = 0)), "nothing says it is the one downloaded")
    }

    @Test
    fun aDownloadedConcertPlaysFromItsDownloadWhenTheListWasLoadedOnline() {
        assertEquals("tagged.movpkg", playedWith(saturday))
        engine.stop()
        assertEquals("untagged.movpkg", playedWith(saturday.copy(durationMs = 3_602_002)))
    }

    @Test
    fun theOfflineGalleryPlaysEachDownload() {
        PublishedFeed.publish(listOf(sundayLive))
        val tiles = IOSDownloads.states.value.values.toOfflineEvents()

        val files = tiles.map { tile ->
            engine.open(tile.streamUrl).localFile?.lastPathComponent.also { engine.stop() }
        }

        assertEquals(listOf<String?>("tagged.movpkg", "untagged.movpkg"), files)
    }

    @Test
    fun theNextConcertDoesNotContinueTheOneThatPlays() {
        PublishedFeed.publish(listOf(saturday))
        val first = engine.open(address)
        assertNotNull(first.localFile)
        assertSame(first, engine.open(address), "the same concert goes on")

        PublishedFeed.publish(listOf(sundayLive))
        val second = engine.open(address)

        assertNotSame(first, second)
        assertNull(second.localFile)
    }

    @Test
    fun aNewConcertDoesNotShowTheDownloadsTick() {
        val downloads = IOSDownloads.states.value.values

        assertNull(downloads.downloadOf(sundayLive))
        assertEquals(tagged.eventNumber, downloads.downloadOf(saturday)?.eventNumber)
    }
}
