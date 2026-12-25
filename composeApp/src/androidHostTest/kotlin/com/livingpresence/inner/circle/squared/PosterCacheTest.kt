package com.livingpresence.inner.circle.squared

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.RenditionTier
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Posters outlive the process, and a concert outlives neither its address nor its number. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PosterCacheTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val saturday = EventInfo(
        eventNumber = FeedConfig.CONCERT_EVENT_NUMBER_BASE,
        isLive = false,
        durationMs = 4_821_820,
        title = "Concert",
        streamUrl = "https://public.example/live/event15/playlist.m3u8?DVR",
    )

    private suspend fun posterOf(event: EventInfo): Bitmap? = PreviewFrameEngine(context).requestFrame(
        event.pictureKey(System.currentTimeMillis()), event.streamUrl, width = 284, height = 160, mayCapture = false,
    )

    private fun savePoster(name: String) {
        val poster = Bitmap.createBitmap(284, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val dir = File(context.cacheDir, "media_thumbnails").apply { mkdirs() }
        File(dir, "frame_$name.jpg").outputStream().use { poster.compress(Bitmap.CompressFormat.JPEG, 85, it) }
    }

    @Test
    fun aNewConcertDoesNotShowAnOlderOnesPoster() = runTest {
        savePoster(saturday.pictureKey(System.currentTimeMillis()))
        // One saved by a version that named them by event number.
        savePoster("${saturday.eventNumber}")

        assertNotNull(posterOf(saturday))
        assertNull(posterOf(saturday.copy(durationMs = 5_103_100)))
        assertNull(posterOf(saturday.copy(isLive = true)))
    }

    @Test
    fun aDownloadShowsItsConcertsPosterOffline() = runTest {
        savePoster(saturday.pictureKey(System.currentTimeMillis()))
        val download = EventDownloadState(
            1_100_000, DownloadStatus.COMPLETED, 100f, saturday.taggedDownloadUrl(RenditionTier.P360),
        )

        assertNotNull(posterOf(listOf(download).toOfflineEvents().single()))
    }
}
