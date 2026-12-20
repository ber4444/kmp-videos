package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadButtonLabelTest {

    @Test
    fun everyStateSaysWhatItIsAndWhatATapDoes() {
        val title = "Concert 12"
        assertEquals("Concert 12 downloaded. Remove download", downloadButtonLabel(DownloadStatus.COMPLETED, 100f, title))
        assertEquals("Downloading Concert 12, 40 percent. Cancel", downloadButtonLabel(DownloadStatus.DOWNLOADING, 40.7f, title))
        assertEquals("Concert 12 queued for download. Cancel", downloadButtonLabel(DownloadStatus.QUEUED, 0f, title))
        assertEquals("Concert 12 waiting for a network to download. Cancel", downloadButtonLabel(DownloadStatus.WAITING, 0f, title))
        assertEquals("Download of Concert 12 failed. Try again", downloadButtonLabel(DownloadStatus.FAILED, 0f, title))
        assertEquals("Download Concert 12", downloadButtonLabel(DownloadStatus.NOT_DOWNLOADED, 0f, title))
        assertEquals("Download Concert 12", downloadButtonLabel(DownloadStatus.REMOVING, 0f, title))
    }

    @Test
    fun everyTapThatWouldDeleteSomethingAsksFirst() {
        assertEquals(RemovalPrompt.REMOVE_DOWNLOAD, removalPromptFor(DownloadStatus.COMPLETED))
        assertEquals(RemovalPrompt.STOP_DOWNLOAD, removalPromptFor(DownloadStatus.DOWNLOADING))
        assertEquals(RemovalPrompt.STOP_DOWNLOAD, removalPromptFor(DownloadStatus.QUEUED))
        assertEquals(RemovalPrompt.STOP_DOWNLOAD, removalPromptFor(DownloadStatus.WAITING))
        assertNull(removalPromptFor(DownloadStatus.FAILED))
        assertNull(removalPromptFor(DownloadStatus.NOT_DOWNLOADED))
        assertNull(removalPromptFor(DownloadStatus.REMOVING))
    }
}
