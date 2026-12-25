package com.livingpresence.inner.circle.squared

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.media3.test.utils.FakeDataSet
import androidx.media3.test.utils.FakeDataSource
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two concerts downloaded from one address, through Media3's own downloader and cache. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadCacheTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var cache: SimpleCache

    @Before
    fun setUp() {
        cache = SimpleCache(File(context.cacheDir, "download-cache-test"), NoOpCacheEvictor(), StandaloneDatabaseProvider(context))
    }

    @After
    fun tearDown() = cache.release()

    /** What the address serves: a new [token] in the names each time, as Wowza does. */
    private fun server(token: String, segments: Int): FakeDataSet {
        val folder = ADDRESS.substringBeforeLast('/')
        val names = (0 until segments).map { "media_${token}_$it.ts" }
        val media = names.joinToString("\n", "#EXTM3U\n#EXT-X-TARGETDURATION:4\n", "\n#EXT-X-ENDLIST\n") { "#EXTINF:2.002,\n$it" }
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=507000\nchunklist_$token.m3u8\n"
        val data = FakeDataSet().setData("$folder/chunklist_$token.m3u8", media.encodeToByteArray())
        // The fake server goes by the whole URL. A real one is never sent the fragment.
        for (url in listOf(ADDRESS, SATURDAY, SUNDAY)) data.setData(url, master.encodeToByteArray())
        names.forEach { data.setData("$folder/$it", ByteArray(10)) }
        return data
    }

    private fun downloader(url: String, server: FakeDataSet) = HlsDownloader.Factory(
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(FakeDataSource.Factory().setFakeDataSet(server)),
    ).create(MediaItem.fromUri(Uri.parse(url)))

    private fun download(url: String, server: FakeDataSet) = downloader(url, server).download(null)

    @Test
    fun aNewConcertIsDownloadedAndNotTheOlderOneAgain() {
        download(SATURDAY, server("w1", segments = 30))

        download(SUNDAY, server("w2", segments = 50))

        assertEquals(60_060, cachedRecordingMs(cache, SATURDAY))
        assertEquals(100_100, cachedRecordingMs(cache, SUNDAY))
    }

    /** The oldest downloads have no tag, and one may still be there. */
    @Test
    fun anUntaggedDownloadIsMeasuredAndLeftAlone() {
        download(ADDRESS, server("w1", segments = 30))
        assertEquals(60_060, cachedRecordingMs(cache, ADDRESS))

        download(SUNDAY, server("w2", segments = 50))

        assertEquals(60_060, cachedRecordingMs(cache, ADDRESS))
        assertEquals(100_100, cachedRecordingMs(cache, SUNDAY))
    }

    @Test
    fun removingOneConcertLeavesTheOther() {
        download(SATURDAY, server("w1", segments = 30))
        val sunday = server("w2", segments = 50)
        download(SUNDAY, sunday)

        downloader(SATURDAY, sunday).remove()

        assertEquals(0, cachedRecordingMs(cache, SATURDAY))
        assertEquals(100_100, cachedRecordingMs(cache, SUNDAY))
        assertTrue(cache.keys.none { "_w1" in it }, "nothing of it is left behind")
    }

    private companion object {
        const val ADDRESS = "https://public.example/live/event15_360p/playlist.m3u8?DVR"
        const val SATURDAY = "$ADDRESS#recording=60060"
        const val SUNDAY = "$ADDRESS#recording=100100"
    }
}
