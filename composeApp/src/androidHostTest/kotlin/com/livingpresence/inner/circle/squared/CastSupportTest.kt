package com.livingpresence.inner.circle.squared

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.livingpresence.mediakit.EventInfo
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a Cast device is handed: the feed entry's stream URL, never the `data:` ladder or
 * the car's audio-only chunklist that this device plays.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CastSupportTest {

    private val streamUrl = "https://streams.example/7.m3u8"
    private val ladder = "data:application/x-mpegURL;base64,I0VYVE0zVQ=="

    @After
    fun tearDown() {
        PublishedFeed.clear()
    }

    @Test
    fun aLadderIsCastAsTheStreamItWasBuiltFrom() {
        PublishedFeed.publish(listOf(EventInfo(eventNumber = 7, isLive = false, durationMs = 0, title = "Spring concert", streamUrl = streamUrl)))
        val item = playbackMediaItem(uri = ladder, sourceUrl = streamUrl)

        val cast = item.forCast()

        assertEquals(streamUrl, cast.localConfiguration?.uri.toString())
        assertEquals(MimeTypes.APPLICATION_M3U8, cast.localConfiguration?.mimeType)
        assertEquals("event:7", cast.mediaId)
        assertEquals("Spring concert", cast.mediaMetadata.title)
        // This device keeps playing its own ladder; only the copy for the receiver changes.
        assertEquals(ladder, item.localConfiguration?.uri.toString())
    }

    @Test
    fun aCarsAudioOnlyItemIsCastWithVideo() {
        val item = playbackMediaItem(
            uri = "https://streams.example/7_aac/chunklist.m3u8",
            title = "Spring concert",
            mediaId = CarMediaIds.forEvent(7),
            castUri = streamUrl,
        )

        assertEquals(streamUrl, item.forCast().localConfiguration?.uri.toString())
    }

    @Test
    fun anItemWithNoStreamUrlIsCastAsItIs() {
        val item = demoMediaItem(url = "https://clips.example/demo.mp4", title = "Demo")

        assertSame(item, item.forCast())
    }

    @Test
    fun theReceiverIsNeverSentTheDataUri() {
        val item = playbackMediaItem(uri = ladder, sourceUrl = streamUrl)

        val media = assertNotNull(CastStreamConverter().toMediaQueueItem(item).media)

        val sent = listOfNotNull(media.contentId, media.contentUrl, media.customData?.toString())
        assertTrue(sent.none { "data:" in it }, "Sent to the receiver: $sent")
        assertTrue(streamUrl in listOfNotNull(media.contentId, media.contentUrl), "Sent to the receiver: $sent")
    }
}
