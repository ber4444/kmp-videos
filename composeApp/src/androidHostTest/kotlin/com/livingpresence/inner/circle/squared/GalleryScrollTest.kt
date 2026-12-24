package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.v2.runComposeUiTest
import com.livingpresence.mediakit.EventInfo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Where the gallery ends up when a reload adds newer events at the front (issue 223). */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class GalleryScrollTest {

    private fun events(newest: Int) = (newest downTo 1).map {
        EventInfo(
            eventNumber = it,
            isLive = false,
            durationMs = 60_000L,
            title = "Event $it",
            streamUrl = "https://stream.invalid/$it.m3u8",
        )
    }

    @Test
    fun someoneAtTheTopSeesTheNewestEventAfterAReload() = runComposeUiTest {
        var shown by mutableStateOf(events(newest = 10))
        setContent {
            InnerCircleSquaredTheme {
                LiveEventsGallery(shown, isLoading = false, error = null, onPlayEvent = {}, onRetry = {})
            }
        }
        onNodeWithText("Event 10").assertIsDisplayed()

        shown = events(newest = 13)

        onNodeWithText("Event 13").assertIsDisplayed()
    }

    @Test
    fun someoneFurtherDownKeepsTheirPlace() = runComposeUiTest {
        var shown by mutableStateOf(events(newest = 10))
        setContent {
            InnerCircleSquaredTheme {
                LiveEventsGallery(shown, isLoading = false, error = null, onPlayEvent = {}, onRetry = {})
            }
        }
        onNode(hasScrollToIndexAction()).performScrollToIndex(5)
        onNodeWithText("Event 5").assertIsDisplayed()

        shown = events(newest = 13)

        onNodeWithText("Event 5").assertIsDisplayed()
        onNodeWithText("Event 13").assertDoesNotExist()
    }
}
