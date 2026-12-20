package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * The tile's download button (issue 211). One tap on the check used to delete a
 * finished download outright, and no state of the button had a label.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadAffordanceTest {

    private fun state(status: DownloadStatus, percent: Float = 0f) =
        EventDownloadState(eventNumber = 12, state = status, percent = percent)

    @Test
    fun aTapOnAFinishedDownloadAsksBeforeRemovingIt() = runComposeUiTest {
        var removals = 0
        setContent {
            InnerCircleSquaredTheme {
                DownloadAffordance(
                    state = state(DownloadStatus.COMPLETED, 100f),
                    title = "Concert 12",
                    onDownload = {},
                    onRemove = { removals++ },
                )
            }
        }

        onNodeWithContentDescription("Concert 12 downloaded. Remove download").performClick()
        onNodeWithText("Remove download?").assertIsDisplayed()
        runOnIdle { assertEquals(0, removals) }

        onNodeWithText("Keep").performClick()
        onNodeWithText("Remove download?").assertDoesNotExist()
        runOnIdle { assertEquals(0, removals) }

        onNodeWithContentDescription("Concert 12 downloaded. Remove download").performClick()
        onNodeWithText("Remove").performClick()
        runOnIdle { assertEquals(1, removals) }
        onNodeWithText("Remove download?").assertDoesNotExist()
    }

    @Test
    fun aTapOnADownloadInProgressAsksBeforeCancellingIt() = runComposeUiTest {
        var removals = 0
        setContent {
            InnerCircleSquaredTheme {
                DownloadAffordance(
                    state = state(DownloadStatus.DOWNLOADING, 40f),
                    title = "Concert 12",
                    onDownload = {},
                    onRemove = { removals++ },
                )
            }
        }

        onNodeWithContentDescription("Downloading Concert 12, 40 percent. Cancel").performClick()
        onNodeWithText("Stop downloading?").assertIsDisplayed()
        runOnIdle { assertEquals(0, removals) }

        onNodeWithText("Stop").performClick()
        runOnIdle { assertEquals(1, removals) }
    }

    @Test
    fun aDownloadThatFinishesWhileTheStopQuestionIsOpenIsKept() = runComposeUiTest {
        var removals = 0
        var current by mutableStateOf(state(DownloadStatus.DOWNLOADING, 99f))
        setContent {
            InnerCircleSquaredTheme {
                DownloadAffordance(
                    state = current,
                    title = "Concert 12",
                    onDownload = {},
                    onRemove = { removals++ },
                )
            }
        }

        onNodeWithContentDescription("Downloading Concert 12, 99 percent. Cancel").performClick()
        onNodeWithText("Stop downloading?").assertIsDisplayed()

        current = state(DownloadStatus.COMPLETED, 100f)
        waitForIdle()

        onNodeWithText("Stop downloading?").assertDoesNotExist()
        onNodeWithText("Remove download?").assertDoesNotExist()
        runOnIdle { assertEquals(0, removals) }
    }

    @Test
    fun downloadingStartsAtOnce() = runComposeUiTest {
        var downloads = 0
        setContent {
            InnerCircleSquaredTheme {
                DownloadAffordance(
                    state = null,
                    title = "Concert 12",
                    onDownload = { downloads++ },
                    onRemove = {},
                )
            }
        }

        onNodeWithContentDescription("Download Concert 12").performClick()
        runOnIdle { assertEquals(1, downloads) }
    }
}
