package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val STREAM_HOST = "https://stream.example:443"
private const val RELAY_BASE = "https://tokens.example/v1/concerts/relay"

/**
 * Where the scrub preview reads its `_160p` frames from ([siblingRenditionUrl]).
 *
 * The regression: the preview engine built `_160p` from the [MediaKitConfig.Default]
 * it captured when it was created, at app start, before any feed policy had
 * issued a host. Every account then asked ExoPlayer for
 * `/live/event13_160p/playlist.m3u8?DVR`, a bare path that failed with a
 * `FileNotFoundException`, and the bubble only ever showed the time. These pin
 * the sibling to the URL being played, whatever the default holds.
 */
class ScrubPreviewUrlTest {

    private var previousHost: String = ""

    @Before
    fun rememberTheDefaultHost() {
        previousHost = MediaKitConfig.defaultHost
    }

    @After
    fun restoreTheDefaultHost() {
        MediaKitConfig.defaultHost = previousHost
    }

    @Test
    fun anAbsoluteStreamUrlKeepsItsHost() {
        MediaKitConfig.defaultHost = ""

        assertEquals(
            "$STREAM_HOST/live/event13_160p/playlist.m3u8?DVR",
            siblingRenditionUrl("$STREAM_HOST/live/event13/playlist.m3u8?DVR", RenditionTier.P160),
        )
    }

    @Test
    fun aRelayedStreamUrlKeepsTheRelayPath() {
        MediaKitConfig.defaultHost = ""

        assertEquals(
            "$RELAY_BASE/live/event13_160p/playlist.m3u8?DVR",
            siblingRenditionUrl("$RELAY_BASE/live/event13/playlist.m3u8?DVR", RenditionTier.P160),
        )
    }

    @Test
    fun theStreamUrlWinsOverAnotherDefaultHost() {
        // A member's default host is set, but this stream is relayed; its own
        // frames are on the relay.
        MediaKitConfig.defaultHost = STREAM_HOST

        assertEquals(
            "$RELAY_BASE/live/event13_160p/playlist.m3u8?DVR",
            siblingRenditionUrl("$RELAY_BASE/live/event13/playlist.m3u8?DVR", RenditionTier.P160),
        )
    }

    @Test
    fun aRenditionUrlFindsItsSiblingsToo() {
        assertEquals(
            "$STREAM_HOST/live/event13_160p/playlist.m3u8?DVR",
            siblingRenditionUrl("$STREAM_HOST/live/event13_360p/playlist.m3u8?DVR", RenditionTier.P160),
        )
    }

    @Test
    fun aServerRelativePathHasNoSiblingRatherThanAHostlessOne() {
        // Nothing to resolve it against: the bubble shows the time alone, rather
        // than handing ExoPlayer the bare path that failed.
        MediaKitConfig.defaultHost = STREAM_HOST

        assertNull(siblingRenditionUrl("/live/event13/playlist.m3u8?DVR", RenditionTier.P160))
    }

    @Test
    fun aFeedExtraHasNoSiblings() {
        assertNull(siblingRenditionUrl("$STREAM_HOST/vod/a-talk/playlist.m3u8", RenditionTier.P160))
    }
}
