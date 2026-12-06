package com.livingpresence.inner.circle.squared

import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.ListenableFuture
import com.livingpresence.inner.circle.squared.transcription.captionMenuOptions
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Android Auto browse tree: what a car may list and play, who may ask, and what
 * "play" with nothing loaded does.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarMediaLibraryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val feed = listOf(
        EventInfo(eventNumber = 42, isLive = true, durationMs = 0, title = "Live from the hall"),
        EventInfo(eventNumber = 7, isLive = false, durationMs = 60_000, title = "Spring concert"),
    )
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaLibrarySession
    private lateinit var lastPlayed: LastPlayedStore
    private val resolved = mutableListOf<EventInfo>()
    private var captionStops = 0

    @Before
    fun setUp() {
        lastPlayed = LastPlayedStore(context.getSharedPreferences("car_playback_test", Context.MODE_PRIVATE))
        lastPlayed.mediaId = null
        player = ExoPlayer.Builder(context).build()
        session = MediaLibrarySession.Builder(context, player, callback()).setId("car-test").build()
    }

    @After
    fun tearDown() {
        session.release()
        player.release()
        PublishedFeed.clear()
    }

    private fun callback(
        catalog: CarCatalog = CarCatalog(FailingHttpClient, publishedFeed = MutableStateFlow(feed)),
        carConnected: Boolean = false,
    ) = CarLibraryCallback(
        appPackageName = context.packageName,
        // Nothing here really suspends (fake feed, fake resolver), so every future
        // completes before the call returns.
        scope = CoroutineScope(Dispatchers.Unconfined),
        catalog = catalog,
        resolveItem = { event ->
            resolved += event
            playbackMediaItem(
                uri = "https://streams.example/${event.eventNumber}.m3u8",
                title = event.title,
                mediaId = CarMediaIds.forEvent(event.eventNumber),
            )
        },
        lastPlayed = lastPlayed,
        stopCaptions = { captionStops++ },
        carConnected = { carConnected },
    )

    private fun controller(packageName: String, trusted: Boolean) =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            packageName,
            /* pid = */ 0,
            /* uid = */ 0,
            /* libraryVersion = */ 0,
            /* interfaceVersion = */ 0,
            trusted,
            Bundle.EMPTY,
            /* isPackageNameVerified = */ true,
        )

    private val androidAuto get() = controller("com.google.android.projection.gearhead", trusted = true)
    private val stranger get() = controller("com.example.snoop", trusted = false)
    private val ownApp get() = controller(context.packageName, trusted = false)

    @Test
    fun mediaIdsRoundTripAndRejectOtherShapes() {
        assertEquals(42, CarMediaIds.eventNumberOf(CarMediaIds.forEvent(42)))
        assertNull(CarMediaIds.eventNumberOf(CarMediaIds.ROOT))
        assertNull(CarMediaIds.eventNumberOf("event:abc"))
        assertNull(CarMediaIds.eventNumberOf("42"))
    }

    @Test
    fun browsePageHandlesTheAllAtOncePageSize() {
        val list = (1..5).toList()
        assertEquals(list, list.browsePage(page = 0, pageSize = Int.MAX_VALUE))
        assertEquals(listOf(3, 4), list.browsePage(page = 1, pageSize = 2))
        assertEquals(listOf(5), list.browsePage(page = 2, pageSize = 2))
        assertEquals(emptyList(), list.browsePage(page = 1, pageSize = Int.MAX_VALUE))
    }

    @Test
    fun androidAutoBrowsesTheFeedAsPlayableRows() {
        val root = session.callbackRoot(androidAuto)
        assertEquals(LibraryResult.RESULT_SUCCESS, root.resultCode)
        assertEquals(CarMediaIds.ROOT, root.value?.mediaId)

        val children = callback().onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get()

        val items = children.value.orEmpty()
        assertEquals(listOf("event:42", "event:7"), items.map { it.mediaId })
        assertEquals("Live from the hall", items[0].mediaMetadata.title)
        assertEquals("Live", items[0].mediaMetadata.subtitle)
        assertTrue(items.all { it.mediaMetadata.isPlayable == true && it.mediaMetadata.isBrowsable == false })
    }

    @Test
    fun anUntrustedAppLearnsNothingAboutTheFeed() {
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, session.callbackRoot(stranger).resultCode)
        val children = callback().onGetChildren(session, stranger, CarMediaIds.ROOT, 0, 10, null).get()
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, children.resultCode)
        val item = callback().onGetItem(session, stranger, "event:42").get()
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, item.resultCode)
        // Nor is it told when the feed changes: only subscribers are, and it cannot subscribe.
        val subscription = callback().onSubscribe(session, stranger, CarMediaIds.ROOT, null).get()
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, subscription.resultCode)
    }

    /**
     * The bug this guards: on a cold start with no public concerts the car listed nothing,
     * and signing in on the phone never reached it until the car reconnected. Here a real
     * [MediaBrowser] stands in for the car (as the app's own package, which may browse).
     */
    @Test
    fun aFeedPublishedAfterTheCarSubscribedMakesItReload() {
        val library = callback(CarCatalog(FailingHttpClient, concertsManifestUrl = { "" }))
        val feedPlayer = ExoPlayer.Builder(context).build()
        val feedSession = MediaLibrarySession.Builder(context, feedPlayer, library).setId("car-feed-test").build()
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { library.notifyFeedChanges(feedSession) }
        val changed = mutableListOf<String>()
        val browserFuture = MediaBrowser.Builder(context, feedSession.token)
            .setListener(
                object : MediaBrowser.Listener {
                    override fun onChildrenChanged(
                        browser: MediaBrowser,
                        parentId: String,
                        itemCount: Int,
                        params: LibraryParams?,
                    ) {
                        changed += parentId
                    }
                },
            )
            .buildAsync()
        try {
            val browser = browserFuture.await()
            assertEquals(LibraryResult.RESULT_SUCCESS, browser.subscribe(CarMediaIds.ROOT, null).await().resultCode)
            assertEquals(emptyList(), browser.rootChildIds(), "cold start, signed out, no concerts")
            // Media3 notifies once on subscribing; only what follows a publish counts here.
            idleMainLooper()
            changed.clear()

            PublishedFeed.publish(feed)
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.ROOT), changed)
            assertEquals(listOf("event:42", "event:7"), browser.rootChildIds())

            changed.clear()
            PublishedFeed.clear()
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.ROOT), changed, "signing out must reach the car too")
            assertEquals(emptyList(), browser.rootChildIds())
        } finally {
            watcher.cancel()
            MediaBrowser.releaseFuture(browserFuture)
            feedSession.release()
            feedPlayer.release()
        }
    }

    @Test
    fun aCarPlaysByMediaIdAsAudioOnly() {
        val items = callback()
            .onAddMediaItems(session, androidAuto, mutableListOf(MediaItem.Builder().setMediaId("event:7").build()))
            .get()

        assertEquals(listOf(7), resolved.map { it.eventNumber })
        assertEquals("https://streams.example/7.m3u8", items.single().localConfiguration?.uri.toString())
        assertEquals("Spring concert", items.single().mediaMetadata.title)
        assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
        assertEquals(1, captionStops, "a car taking over must close any caption stream")
    }

    @Test
    fun theAppsOwnItemsPassThroughWithVideoLeftOn() {
        val own = playbackMediaItem(uri = "https://streams.example/own.m3u8", title = "Own", mediaId = null)

        val items = callback().onAddMediaItems(session, ownApp, mutableListOf(own)).get()

        assertEquals(listOf(own), items)
        assertTrue(resolved.isEmpty())
        assertFalse(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
        assertEquals(0, captionStops, "the player screen owns its own captions")
    }

    @Test
    fun connectedToACarTheAppsOwnFeedEventPlaysAsTheCarsAudio() {
        val own = playbackMediaItem(uri = "data:application/x-mpegURL;base64,LADDER", title = "Spring concert", mediaId = "event:7")

        val items = callback(carConnected = true).onAddMediaItems(session, ownApp, mutableListOf(own)).get()

        assertEquals(listOf(7), resolved.map { it.eventNumber })
        assertEquals("https://streams.example/7.m3u8", items.single().localConfiguration?.uri.toString())
        assertEquals("event:7", items.single().mediaId)
        assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
        assertEquals(1, captionStops)
    }

    @Test
    fun connectedToACarAnOwnItemWithNothingToResolvePlaysAsItIsWithVideoOff() {
        val outsideTheFeed = playbackMediaItem(uri = "https://streams.example/own.m3u8", title = "Own", mediaId = null)
        val goneFromTheFeed = playbackMediaItem(uri = "https://streams.example/99.m3u8", title = "Gone", mediaId = "event:99")

        val items = callback(carConnected = true)
            .onAddMediaItems(session, ownApp, mutableListOf(outsideTheFeed, goneFromTheFeed))
            .get()

        assertEquals(listOf(outsideTheFeed, goneFromTheFeed), items, "a failed resolution keeps the screen's item")
        assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
        assertEquals(1, captionStops)
    }

    @Test
    fun anUntrustedAppCannotPlayByMediaId() {
        val future = callback()
            .onAddMediaItems(session, stranger, mutableListOf(MediaItem.Builder().setMediaId("event:7").build()))

        assertFailsWith<ExecutionException> { future.get() }
        assertTrue(resolved.isEmpty())
        assertEquals(0, captionStops)
    }

    @Test
    fun playWithNothingLoadedResumesTheLastFeedEntry() {
        assertFailsWith<ExecutionException> {
            callback().onPlaybackResumption(session, androidAuto, true).get()
        }

        lastPlayed.mediaId = "event:42"
        val resumed = callback().onPlaybackResumption(session, androidAuto, true).get()

        assertEquals("event:42", resumed.mediaItems.single().mediaId)
        assertEquals(0, resumed.startIndex)
        assertEquals(1, captionStops)
        assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
    }

    @Test
    fun aCarPlaysTheAudioOnlyRenditionNotTheLadder() {
        val ladder = LadderMediaSourceBuilder.ItemResult(
            mediaItemUri = "data:application/x-mpegURL;base64,AAAA",
            renditions = listOf(
                rendition(RenditionTier.P720, "https://streams.example/live/event7/chunklist_w1.m3u8"),
                rendition(RenditionTier.AUDIO, "https://streams.example/live/event7_aac/chunklist_w2.m3u8"),
            ),
        )

        assertEquals("https://streams.example/live/event7_aac/chunklist_w2.m3u8", ladder.carPlaybackUri())
    }

    @Test
    fun withoutAnAudioRenditionTheCarFallsBackToTheResolvedUri() {
        val noLadder = LadderMediaSourceBuilder.ItemResult("https://streams.example/7.m3u8", renditions = null)
        val videoOnly = LadderMediaSourceBuilder.ItemResult(
            mediaItemUri = "data:application/x-mpegURL;base64,AAAA",
            renditions = listOf(rendition(RenditionTier.P360, "https://streams.example/live/event7_360p/c.m3u8")),
        )

        assertEquals("https://streams.example/7.m3u8", noLadder.carPlaybackUri())
        assertEquals("data:application/x-mpegURL;base64,AAAA", videoOnly.carPlaybackUri())
    }

    @Test
    fun captionsStreamOnlyWhileSomeoneCanSeeThePlayer() {
        val options = captionMenuOptions(deviceTarget = "hu")
        val off = options.first { !it.captionsOn }
        val on = options.first { it.captionsOn }

        assertTrue(captionsShouldStream(available = true, active = true, selected = on))
        assertFalse(captionsShouldStream(available = true, active = false, selected = on), "phone locked in the car")
        assertFalse(captionsShouldStream(available = false, active = true, selected = on), "a concert")
        assertFalse(captionsShouldStream(available = true, active = true, selected = off), "No translation")
    }

    @Test
    fun aResumedEntryThatLeftTheFeedIsNotPlayed() {
        lastPlayed.mediaId = "event:999"

        assertFailsWith<ExecutionException> {
            callback().onPlaybackResumption(session, androidAuto, true).get()
        }
    }

    @Test
    fun theCatalogPrefersTheGallerysFeedOverConcerts() = runTest {
        val catalog = CarCatalog(FailingHttpClient, publishedFeed = MutableStateFlow(feed))

        assertEquals(feed, catalog.events())
    }

    @Test
    fun aColdStartListsThePublicConcertsInTheConcertRange() = runTest {
        val manifestUrl = "https://tokens.example/v1/concerts/manifest.txt"
        val streamUrl = "https://tokens.example/v1/concerts/1/playlist.m3u8"
        val client = HttpClient(
            MockEngine { request ->
                when (request.url.toString()) {
                    manifestUrl -> respond("$streamUrl | Night One")
                    streamUrl -> respond(VOD_PLAYLIST)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            },
        )
        val catalog = CarCatalog(client, concertsManifestUrl = { manifestUrl }, publishedFeed = MutableStateFlow(emptyList()))

        val events = catalog.events()

        assertEquals(listOf(FeedConfig.CONCERT_EVENT_NUMBER_BASE), events.map { it.eventNumber })
        assertEquals("Night One", events.single().title)
        client.close()
    }

    @Test
    fun thePlayerScreensItemTakesItsTitleFromTheFeedNotTheDataUri() {
        PublishedFeed.publish(listOf(EventInfo(eventNumber = 7, isLive = false, durationMs = 0, title = "Spring concert", streamUrl = "https://streams.example/7.m3u8")))

        val item = playbackMediaItem(uri = "data:application/x-mpegURL;base64,AAAA", sourceUrl = "https://streams.example/7.m3u8")

        assertEquals("Spring concert", item.mediaMetadata.title)
        assertEquals("event:7", item.mediaId)
    }

    private fun rendition(tier: RenditionTier, chunklistUri: String) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = 100_000,
        width = 0,
        height = 0,
        codecs = "mp4a.40.2",
        chunklistUri = chunklistUri,
    )

    private fun MediaBrowser.rootChildIds(): List<String>? =
        getChildren(CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).await().value?.map { it.mediaId }

    /** Runs the main looper, which carries the session and browser messages, until [this] completes. */
    private fun <T> ListenableFuture<T>.await(): T {
        runMainLooperUntil { isDone }
        return get()
    }

    private fun idleMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    private fun MediaLibrarySession.callbackRoot(browser: MediaSession.ControllerInfo): LibraryResult<MediaItem> =
        callback().onGetLibraryRoot(this, browser, null).get()

    private companion object {
        /** Any request reaching the network fails the test's expectations loudly. */
        val FailingHttpClient = HttpClient(MockEngine { respond("", HttpStatusCode.InternalServerError) })

        val VOD_PLAYLIST = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXTINF:10.0,
            seg0.ts
            #EXT-X-ENDLIST
        """.trimIndent()
    }
}
