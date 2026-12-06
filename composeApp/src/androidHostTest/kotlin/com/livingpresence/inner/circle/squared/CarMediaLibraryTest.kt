package com.livingpresence.inner.circle.squared

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.core.os.BundleCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.core.app.ApplicationProvider
import com.google.common.collect.ImmutableList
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
import java.io.IOException
import java.util.concurrent.ExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
        openApp: PendingIntent? = null,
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
        openApp = openApp,
        stopCaptions = { captionStops++ },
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
     * Signed out with no public concerts, Android Auto used to show a bare "No items". The
     * code is the one Media3 copies into the platform PlaybackState for a legacy browser,
     * where Android Auto reads the message and the button.
     */
    @Test
    fun aCarWithNothingToListIsToldToConnectOnThePhone() {
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(Intent.ACTION_MAIN).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val nothing = CarCatalog(FailingHttpClient, concertsManifestUrl = { "" }, publishedFeed = MutableStateFlow(emptyList()))

        val children = callback(nothing, openApp).onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get()

        assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, children.resultCode)
        val error = assertNotNull(children.sessionError)
        assertEquals(CAR_NOTHING_TO_LIST_MESSAGE, error.message)
        assertEquals(CAR_OPEN_APP_LABEL, error.extras.getString(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT))
        assertEquals(
            openApp,
            BundleCompat.getParcelable(error.extras, MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT, PendingIntent::class.java),
        )
        // The app's own browser gets the same answer; an untrusted one still learns nothing.
        assertEquals(
            SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED,
            callback(nothing).onGetChildren(session, ownApp, CarMediaIds.ROOT, 0, 10, null).get().resultCode,
        )
        assertEquals(
            SessionError.ERROR_PERMISSION_DENIED,
            callback(nothing).onGetChildren(session, stranger, CarMediaIds.ROOT, 0, 10, null).get().resultCode,
        )
    }

    @Test
    fun withoutAnAppToOpenTheMessageHasNoButton() {
        val nothing = CarCatalog(FailingHttpClient, concertsManifestUrl = { "" }, publishedFeed = MutableStateFlow(emptyList()))

        val error = assertNotNull(
            callback(nothing).onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get().sessionError,
        )

        assertEquals(CAR_NOTHING_TO_LIST_MESSAGE, error.message)
        assertFalse(error.extras.containsKey(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT))
        assertFalse(error.extras.containsKey(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT))
    }

    @Test
    fun publicConcertsStillListWhileSignedOut() {
        val concerts = CarCatalog(
            concertsClient(manifestBody = "$CONCERT_STREAM_URL | Night One"),
            concertsManifestUrl = { CONCERTS_MANIFEST_URL },
            publishedFeed = MutableStateFlow(emptyList()),
        )

        val children = callback(concerts).onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get()

        assertEquals(LibraryResult.RESULT_SUCCESS, children.resultCode)
        assertEquals(listOf("Night One"), children.value.orEmpty().map { it.mediaMetadata.title.toString() })
    }

    @Test
    fun anEmptyConcertsManifestAlsoAsksForTheConnection() {
        val noConcerts = CarCatalog(
            concertsClient(manifestBody = "# nothing scheduled\n"),
            concertsManifestUrl = { CONCERTS_MANIFEST_URL },
            publishedFeed = MutableStateFlow(emptyList()),
        )

        val children = callback(noConcerts).onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get()

        assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, children.resultCode)
    }

    /**
     * [com.livingpresence.mediakit.ExtraVideoCatalog] reports a manifest it could not fetch
     * (and never cached) as an empty list, so the car cannot tell that apart from no
     * concerts. It asks for the connection then too, which the phone needs the network for.
     */
    @Test
    fun anUnreachableConcertsManifestReadsAsNothingToList() {
        val unreachable = CarCatalog(
            FailingHttpClient,
            concertsManifestUrl = { CONCERTS_MANIFEST_URL },
            publishedFeed = MutableStateFlow(emptyList()),
        )

        val children = callback(unreachable).onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get()

        assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, children.resultCode)
    }

    @Test
    fun aCatalogThatThrowsStaysAnIoError() {
        val broken = CarCatalog(
            FailingHttpClient,
            concertsManifestUrl = { throw IOException("no route") },
            publishedFeed = MutableStateFlow(emptyList()),
        )

        val children = callback(broken).onGetChildren(session, androidAuto, CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).get()

        assertEquals(SessionError.ERROR_IO, children.resultCode)
    }

    @Test
    fun aPagePastTheEndOfTheFeedIsEmptyNotAnError() {
        val children = callback().onGetChildren(session, androidAuto, CarMediaIds.ROOT, 1, Int.MAX_VALUE, null).get()

        assertEquals(LibraryResult.RESULT_SUCCESS, children.resultCode)
        assertEquals(emptyList(), children.value.orEmpty().toList())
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
            // Cold start, signed out, no concerts: the car is told to connect on the phone.
            // The subscription survives the error, which is what lets the publish reach it.
            browser.rootChildren().let { coldStart ->
                assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, coldStart.resultCode)
                assertEquals(CAR_NOTHING_TO_LIST_MESSAGE, coldStart.sessionError?.message)
            }
            // Media3 notifies once on subscribing; only what follows a publish counts here.
            idleMainLooper()
            changed.clear()

            PublishedFeed.publish(feed)
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.ROOT), changed)
            browser.rootChildren().let { signedIn ->
                assertEquals(LibraryResult.RESULT_SUCCESS, signedIn.resultCode, "the message gives way to the feed")
                assertEquals(listOf("event:42", "event:7"), signedIn.value?.map { it.mediaId })
            }

            changed.clear()
            PublishedFeed.clear()
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.ROOT), changed, "signing out must reach the car too")
            assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, browser.rootChildren().resultCode)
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
        val client = concertsClient(manifestBody = "$CONCERT_STREAM_URL | Night One")
        val catalog = CarCatalog(client, concertsManifestUrl = { CONCERTS_MANIFEST_URL }, publishedFeed = MutableStateFlow(emptyList()))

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

    private fun MediaBrowser.rootChildren(): LibraryResult<ImmutableList<MediaItem>> =
        getChildren(CarMediaIds.ROOT, 0, Int.MAX_VALUE, null).await()

    /** Serves [manifestBody] at [CONCERTS_MANIFEST_URL] and a VOD playlist at [CONCERT_STREAM_URL]. */
    private fun concertsClient(manifestBody: String) = HttpClient(
        MockEngine { request ->
            when (request.url.toString()) {
                CONCERTS_MANIFEST_URL -> respond(manifestBody)
                CONCERT_STREAM_URL -> respond(VOD_PLAYLIST)
                else -> respond("", HttpStatusCode.NotFound)
            }
        },
    )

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

        const val CONCERTS_MANIFEST_URL = "https://tokens.example/v1/concerts/manifest.txt"
        const val CONCERT_STREAM_URL = "https://tokens.example/v1/concerts/1/playlist.m3u8"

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
