package com.livingpresence.inner.circle.squared

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.RenditionTier
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Whose tick a tile shows, now that concerts share addresses and list numbers. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class GalleryDownloadsTest {

    private val saturday = EventInfo(
        eventNumber = FeedConfig.CONCERT_EVENT_NUMBER_BASE,
        isLive = false,
        durationMs = 4_821_820,
        title = "Saturday",
        streamUrl = "https://public.example/live/event15/playlist.m3u8?DVR",
    )
    private val removed = mutableListOf<Int>()

    private fun download(event: EventInfo, number: Int = event.eventNumber) = number to EventDownloadState(
        number, DownloadStatus.COMPLETED, 100f, event.taggedDownloadUrl(RenditionTier.P360), event.title,
    )

    private fun ComposeUiTest.show(event: EventInfo, vararg downloads: Pair<Int, EventDownloadState>) = setContent {
        InnerCircleSquaredTheme {
            LiveEventsGallery(
                events = listOf(event),
                isLoading = false,
                error = null,
                onPlayEvent = {},
                onRetry = {},
                downloadStates = mapOf(*downloads),
                onDownload = {},
                onRemoveDownload = { removed += it },
            )
        }
    }

    @Test
    fun aNewConcertDoesNotShowAnOlderOnesTick() = runComposeUiTest {
        show(saturday.copy(title = "Sunday", durationMs = 5_103_100), download(saturday))

        onNodeWithContentDescription("Download Sunday").assertIsDisplayed()
    }

    @Test
    fun aDownloadedConcertKeepsItsTickWhenItMovesInTheList() = runComposeUiTest {
        // It was second in the list. The server has left out the first address since.
        show(saturday, download(saturday, number = saturday.eventNumber + 1))

        onNodeWithContentDescription("Saturday downloaded. Remove download").assertIsDisplayed()
    }

    @Test
    fun removingADownloadRemovesTheOneTheTickStandsFor() = runComposeUiTest {
        val sunday = saturday.copy(title = "Sunday", durationMs = 5_103_100)
        show(sunday, download(saturday), download(sunday, number = 1_100_000))

        onNodeWithContentDescription("Sunday downloaded. Remove download").performClick()
        onNodeWithText("Remove").performClick()

        runOnIdle { assertEquals(listOf(1_100_000), removed) }
    }
}
