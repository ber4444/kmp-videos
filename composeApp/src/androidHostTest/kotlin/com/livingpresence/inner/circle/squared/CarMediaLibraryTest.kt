package com.livingpresence.inner.circle.squared

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import androidx.core.os.BundleCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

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

    /** What the download index holds, as `DownloadCenter.indexSnapshot` reads it. */
    private var downloadStates: Map<Int, EventDownloadState> = emptyMap()
    private val memberSignedIn = MutableStateFlow(false)
    private val downloadIndexChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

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
        carConnected: Boolean = false,
    ) = CarLibraryCallback(
        appPackageName = context.packageName,
        // Nothing here really suspends (fake feed, fake resolver), so every future
        // completes before the call returns.
        scope = CoroutineScope(Dispatchers.Unconfined),
        catalog = catalog,
        downloads = CarDownloads(
            states = { downloadStates },
            indexChanges = downloadIndexChanges,
            memberSignedIn = memberSignedIn,
        ),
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

        assertEquals(15, CarMediaIds.downloadNumberOf(CarMediaIds.forDownload(15)))
        assertNull(CarMediaIds.downloadNumberOf("event:15"), "an event is not a download")
        assertNull(CarMediaIds.eventNumberOf("download:15"), "nor a download an event")
        assertNull(CarMediaIds.downloadNumberOf(CarMediaIds.DOWNLOADS))

        assertTrue(CarMediaIds.isResumable("event:42"))
        assertTrue(CarMediaIds.isResumable("download:15"))
        assertFalse(CarMediaIds.isResumable(CarMediaIds.DOWNLOADS))
        assertFalse(CarMediaIds.isResumable(""))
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

        val children = callback().onGetChildren(session, androidAuto, CarMediaIds.FEED, 0, Int.MAX_VALUE, null).get()

        val items = children.value.orEmpty()
        assertEquals(listOf("event:42", "event:7"), items.map { it.mediaId })
        assertEquals("Live from the hall", items[0].mediaMetadata.title)
        assertEquals("Live", items[0].mediaMetadata.subtitle)
        assertTrue(items.all { it.mediaMetadata.isPlayable == true && it.mediaMetadata.isBrowsable == false })
    }

    @Test
    fun anUntrustedAppLearnsNothingAboutTheFeed() {
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, session.callbackRoot(stranger).resultCode)
        for (parentId in listOf(CarMediaIds.ROOT, CarMediaIds.FEED)) {
            val children = callback().onGetChildren(session, stranger, parentId, 0, 10, null).get()
            assertEquals(SessionError.ERROR_PERMISSION_DENIED, children.resultCode, parentId)
            // Nor is it told when the feed changes: only subscribers are, and it cannot subscribe.
            val subscription = callback().onSubscribe(session, stranger, parentId, null).get()
            assertEquals(SessionError.ERROR_PERMISSION_DENIED, subscription.resultCode, parentId)
        }
        val item = callback().onGetItem(session, stranger, "event:42").get()
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, item.resultCode)
    }

    /**
     * Signed out with no public concerts, no downloads and nothing loaded, Android Auto used
     * to show a bare "No items". The code is the one Media3 copies into the platform
     * PlaybackState for a legacy browser. PlaybackService copies it as a fatal error, the only
     * kind whose message Android Auto draws.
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
        // The message is the root's: the Feed tab itself is only ever a list.
        callback(nothing).onGetChildren(session, androidAuto, CarMediaIds.FEED, 0, Int.MAX_VALUE, null).get().let { feed ->
            assertEquals(LibraryResult.RESULT_SUCCESS, feed.resultCode)
            assertEquals(emptyList(), feed.value.orEmpty().toList())
        }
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

        val children = callback(concerts).onGetChildren(session, androidAuto, CarMediaIds.FEED, 0, Int.MAX_VALUE, null).get()

        assertEquals(LibraryResult.RESULT_SUCCESS, children.resultCode)
        assertEquals(listOf("Night One"), children.value.orEmpty().map { it.mediaMetadata.title.toString() })
    }

    /** A car may start the app with no gallery, and the concerts it loads may outdate a download. */
    @Test
    fun theConcertsTheCarLoadsItselfSayWhichDownloadsAreOutOfDate() = runTest {
        val concerts = CarCatalog(
            concertsClient(manifestBody = "$CONCERT_STREAM_URL | Night One"),
            concertsManifestUrl = { CONCERTS_MANIFEST_URL },
            publishedFeed = MutableStateFlow(emptyList()),
        )

        val listed = concerts.events()

        assertEquals(listOf("Night One"), listed.map { it.title })
        assertEquals(listed, PublishedFeed.lastLoaded.value)
        assertEquals(emptyList(), PublishedFeed.events.value, "the gallery has listed nothing")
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

        val children = callback(broken).onGetChildren(session, androidAuto, CarMediaIds.FEED, 0, Int.MAX_VALUE, null).get()

        assertEquals(SessionError.ERROR_IO, children.resultCode)
        // Not the connect message: a feed that fails to load keeps its tab, which shows the failure.
        assertEquals(listOf(CarMediaIds.FEED), carLists(CarMediaIds.ROOT, broken).ids())
    }

    /**
     * The message is replicated as a fatal error, which takes the session's controls away.
     * With an item loaded, the car and the phone need those, so the car gets its Feed tab,
     * empty.
     */
    @Test
    fun withSomethingLoadedAnEmptyFeedIsAnEmptyTab() {
        val nothing = CarCatalog(FailingHttpClient, concertsManifestUrl = { "" }, publishedFeed = MutableStateFlow(emptyList()))
        player.setMediaItem(playbackMediaItem(uri = "https://streams.example/7.m3u8", title = "Spring concert", mediaId = "event:7"))

        assertEquals(listOf(CarMediaIds.FEED), carLists(CarMediaIds.ROOT, nothing).ids())
        val children = callback(nothing).onGetChildren(session, androidAuto, CarMediaIds.FEED, 0, Int.MAX_VALUE, null).get()
        assertEquals(LibraryResult.RESULT_SUCCESS, children.resultCode)
        assertEquals(emptyList(), children.value.orEmpty().toList())
    }

    @Test
    fun aPagePastTheEndOfTheFeedIsEmptyNotAnError() {
        val children = callback().onGetChildren(session, androidAuto, CarMediaIds.FEED, 1, Int.MAX_VALUE, null).get()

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
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { library.notifyChanges(feedSession) }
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
            // Android Auto subscribes to the root and to each tab it shows.
            for (parentId in listOf(CarMediaIds.ROOT, CarMediaIds.FEED)) {
                assertEquals(LibraryResult.RESULT_SUCCESS, browser.subscribe(parentId, null).await().resultCode)
            }
            // Cold start, signed out, no concerts, no downloads: the root tells the car to
            // connect on the phone. The subscription survives the error, which is what lets
            // the publish reach it.
            browser.children(CarMediaIds.ROOT).let { coldStart ->
                assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, coldStart.resultCode)
                assertEquals(CAR_NOTHING_TO_LIST_MESSAGE, coldStart.sessionError?.message)
            }
            // Media3 notifies once on subscribing; only what follows a publish counts here.
            idleMainLooper()
            changed.clear()

            PublishedFeed.publish(feed)
            idleMainLooper()

            assertEquals(setOf(CarMediaIds.ROOT, CarMediaIds.FEED), changed.toSet())
            browser.children(CarMediaIds.ROOT).let { signedIn ->
                assertEquals(LibraryResult.RESULT_SUCCESS, signedIn.resultCode, "the message gives way to the tabs")
                assertEquals(listOf(CarMediaIds.FEED), signedIn.ids())
            }
            assertEquals(listOf("event:42", "event:7"), browser.childIds(CarMediaIds.FEED))

            changed.clear()
            PublishedFeed.clear()
            idleMainLooper()

            assertEquals(setOf(CarMediaIds.ROOT, CarMediaIds.FEED), changed.toSet(), "signing out must reach the car too")
            assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, browser.children(CarMediaIds.ROOT).resultCode)
        } finally {
            watcher.cancel()
            MediaBrowser.releaseFuture(browserFuture)
            feedSession.release()
            feedPlayer.release()
        }
    }

    @Test
    fun theRootListsTheFeedAndTheDownloadsAsTabs() {
        downloaded(concertDownload)

        val folders = carLists(CarMediaIds.ROOT).value.orEmpty()

        assertEquals(listOf(CarMediaIds.FEED, CarMediaIds.DOWNLOADS), folders.map { it.mediaId })
        assertEquals(listOf("Feed", "Downloads"), folders.map { it.mediaMetadata.title.toString() })
        assertTrue(folders.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
        // Media3's default onSubscribe asks onGetItem, so a car can subscribe to each tab.
        for (folder in listOf(CarMediaIds.FEED, CarMediaIds.DOWNLOADS)) {
            assertEquals(folder, callback().onGetItem(session, androidAuto, folder).get().value?.mediaId)
            assertEquals(LibraryResult.RESULT_SUCCESS, callback().onSubscribe(session, androidAuto, folder, null).get().resultCode)
        }
    }

    @Test
    fun withNothingFinishedTheRootHasNoDownloadsTab() {
        assertEquals(listOf(CarMediaIds.FEED), carLists(CarMediaIds.ROOT).ids(), "nothing downloaded")

        downloaded(unfinished(CONCERT_DOWNLOAD_NUMBER, DownloadStatus.DOWNLOADING))
        assertEquals(listOf(CarMediaIds.FEED), carLists(CarMediaIds.ROOT).ids(), "nothing finished")

        downloaded(memberDownload)
        assertEquals(listOf(CarMediaIds.FEED), carLists(CarMediaIds.ROOT).ids(), "only a member's, and nobody signed in")
    }

    @Test
    fun downloadsListsCompletedDownloadsOnlyWithTheirTitles() {
        memberSignedIn.value = true
        downloaded(
            memberDownload,
            unfinished(16, DownloadStatus.QUEUED),
            unfinished(17, DownloadStatus.WAITING),
            unfinished(18, DownloadStatus.DOWNLOADING),
            unfinished(19, DownloadStatus.FAILED),
            unfinished(20, DownloadStatus.REMOVING),
        )

        val rows = carLists(CarMediaIds.DOWNLOADS).value.orEmpty()

        assertEquals(listOf("download:15"), rows.map { it.mediaId })
        val row = rows.single()
        assertEquals("Autumn recital", row.mediaMetadata.title)
        assertTrue(row.mediaMetadata.isPlayable == true && row.mediaMetadata.isBrowsable == false)
        assertEquals(
            MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED,
            row.mediaMetadata.extras?.getLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS),
        )
        assertEquals("Autumn recital", callback().onGetItem(session, androidAuto, "download:15").get().value?.mediaMetadata?.title)
        assertEquals(
            SessionError.ERROR_BAD_VALUE,
            callback().onGetItem(session, androidAuto, "download:18").get().resultCode,
            "a download still in progress is not a row",
        )
    }

    /** The car lists what the phone's offline gallery would: one feed's downloads, by who is signed in. */
    @Test
    fun downloadsSplitByWhoIsSignedInAsTheGalleryDoes() {
        downloaded(memberDownload, concertDownload)

        assertEquals(listOf(CONCERT_DOWNLOAD_ID), carLists(CarMediaIds.DOWNLOADS).ids(), "signed out: concerts only")
        assertEquals(SessionError.ERROR_BAD_VALUE, callback().onGetItem(session, androidAuto, "download:15").get().resultCode)
        assertFailsWith<ExecutionException> { carPlays("download:15") }

        memberSignedIn.value = true

        assertEquals(listOf("download:15"), carLists(CarMediaIds.DOWNLOADS).ids(), "a member: members' only")
        assertFailsWith<ExecutionException> { carPlays(CONCERT_DOWNLOAD_ID) }
        assertEquals(MEMBER_DOWNLOAD_URI, carPlays("download:15").localConfiguration?.uri.toString())
    }

    @Test
    fun downloadsStillLoadWhenTheFeedCannot() {
        downloaded(concertDownload)
        // A cold start with no signal: nothing published, and the concert list unreachable.
        val unreachable = coldStart { CONCERTS_MANIFEST_URL }
        // A feed whose load fails outright, which the car shows as an error.
        val failing = coldStart { throw IOException("offline") }

        // ExtraVideoCatalog reads an unreachable list as an empty one: see
        // anUnreachableConcertsManifestReadsAsNothingToList. With a download to play, that
        // is an empty tab, not the full-screen message, which would hide the Downloads tab.
        carLists(CarMediaIds.FEED, unreachable).let { feed ->
            assertEquals(LibraryResult.RESULT_SUCCESS, feed.resultCode)
            assertEquals(emptyList(), feed.ids())
        }
        assertEquals(SessionError.ERROR_IO, carLists(CarMediaIds.FEED, failing).resultCode)
        for (catalog in listOf(unreachable, failing)) {
            assertEquals(listOf(CarMediaIds.FEED, CarMediaIds.DOWNLOADS), carLists(CarMediaIds.ROOT, catalog).ids())
            assertEquals(listOf(CONCERT_DOWNLOAD_ID), carLists(CarMediaIds.DOWNLOADS, catalog).ids())
            assertEquals(CONCERT_DOWNLOAD_URI, carPlays(CONCERT_DOWNLOAD_ID, callback(catalog)).localConfiguration?.uri.toString())
        }
    }

    @Test
    fun aCarPlaysADownloadFromTheUriItWasStoredUnderAsAudioOnly() {
        memberSignedIn.value = true
        downloaded(memberDownload)
        // The same event is in the feed, and the feed could resolve it: a download still
        // plays what it stored, from disk, without asking.
        val withSignal = callback(
            CarCatalog(
                FailingHttpClient,
                publishedFeed = MutableStateFlow(
                    feed + EventInfo(eventNumber = 15, isLive = false, durationMs = 0, title = "Autumn recital"),
                ),
            ),
        )

        val item = carPlays("download:15", withSignal)

        assertEquals(MEMBER_DOWNLOAD_URI, item.localConfiguration?.uri.toString())
        assertEquals(MimeTypes.APPLICATION_M3U8, item.localConfiguration?.mimeType)
        assertEquals("download:15", item.mediaId)
        assertEquals("Autumn recital", item.mediaMetadata.title)
        assertTrue(resolved.isEmpty(), "a download is never resolved over the network")
        assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes, "one muxed rendition: video off")
        assertEquals(1, captionStops)
    }

    @Test
    fun anUntrustedAppCannotListOrPlayDownloads() {
        downloaded(concertDownload)
        lastPlayed.mediaId = CONCERT_DOWNLOAD_ID

        val children = callback().onGetChildren(session, stranger, CarMediaIds.DOWNLOADS, 0, 10, null).get()
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, children.resultCode)
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, callback().onGetItem(session, stranger, CONCERT_DOWNLOAD_ID).get().resultCode)
        val subscription = callback().onSubscribe(session, stranger, CarMediaIds.DOWNLOADS, null).get()
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, subscription.resultCode)
        assertFailsWith<ExecutionException> {
            callback()
                .onAddMediaItems(session, stranger, mutableListOf(MediaItem.Builder().setMediaId(CONCERT_DOWNLOAD_ID).build()))
                .get()
        }
        assertFailsWith<ExecutionException> { callback().onPlaybackResumption(session, stranger, true).get() }
        assertEquals(0, captionStops)
        assertFalse(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
    }

    @Test
    fun aDownloadResumesWithNoNetwork() {
        downloaded(concertDownload)
        lastPlayed.mediaId = CONCERT_DOWNLOAD_ID
        val offline = callback(coldStart { throw IOException("offline") })

        val resumed = offline.onPlaybackResumption(session, androidAuto, true).get()

        val item = resumed.mediaItems.single()
        assertEquals(CONCERT_DOWNLOAD_URI, item.localConfiguration?.uri.toString())
        assertEquals(CONCERT_DOWNLOAD_ID, item.mediaId)
        assertEquals("Night Two", item.mediaMetadata.title)
        assertTrue(resolved.isEmpty())
        assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
        assertEquals(1, captionStops)
    }

    @Test
    fun aMembersDownloadStopsResumingAtSignOut() {
        memberSignedIn.value = true
        downloaded(memberDownload)
        lastPlayed.mediaId = "download:15"
        val resumed = callback().onPlaybackResumption(session, androidAuto, true).get().mediaItems.single()
        assertEquals(MEMBER_DOWNLOAD_URI, resumed.localConfiguration?.uri.toString())

        memberSignedIn.value = false

        assertFailsWith<ExecutionException> { callback().onPlaybackResumption(session, androidAuto, true).get() }
    }

    /** A real [MediaBrowser] stands in for the car, as in [aFeedPublishedAfterTheCarSubscribedMakesItReload]. */
    @Test
    fun aFinishedDownloadOrASignInReachesTheCarsDownloadsTab() {
        val library = callback()
        val libraryPlayer = ExoPlayer.Builder(context).build()
        val librarySession = MediaLibrarySession.Builder(context, libraryPlayer, library).setId("car-downloads-test").build()
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { library.notifyChanges(librarySession) }
        val changed = mutableListOf<String>()
        val browserFuture = MediaBrowser.Builder(context, librarySession.token)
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
            assertEquals(LibraryResult.RESULT_SUCCESS, browser.subscribe(CarMediaIds.DOWNLOADS, null).await().resultCode)
            assertEquals(listOf(CarMediaIds.FEED), browser.childIds(CarMediaIds.ROOT))
            idleMainLooper()
            changed.clear()

            // A concert finishes downloading: its row appears, and so does the tab.
            downloaded(concertDownload)
            downloadIndexChanges.tryEmit(Unit)
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.DOWNLOADS, CarMediaIds.ROOT), changed)
            assertEquals(listOf(CarMediaIds.FEED, CarMediaIds.DOWNLOADS), browser.childIds(CarMediaIds.ROOT))
            assertEquals(listOf(CONCERT_DOWNLOAD_ID), browser.childIds(CarMediaIds.DOWNLOADS))

            // Another download starting leaves the tabs alone.
            changed.clear()
            downloaded(concertDownload, unfinished(CONCERT_DOWNLOAD_NUMBER + 1, DownloadStatus.DOWNLOADING))
            downloadIndexChanges.tryEmit(Unit)
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.DOWNLOADS), changed)

            // A member signs in on the phone, and has downloaded nothing: the concert's row
            // goes, and the tab with it.
            changed.clear()
            memberSignedIn.value = true
            idleMainLooper()

            assertEquals(listOf(CarMediaIds.DOWNLOADS, CarMediaIds.ROOT), changed)
            assertEquals(emptyList(), browser.childIds(CarMediaIds.DOWNLOADS))
            assertEquals(listOf(CarMediaIds.FEED), browser.childIds(CarMediaIds.ROOT))
        } finally {
            watcher.cancel()
            MediaBrowser.releaseFuture(browserFuture)
            librarySession.release()
            libraryPlayer.release()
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

    /** A hardware play key reaches the callback as the app's own notification controller. */
    @Test
    fun aPlayKeyInTheCarResumesAsAudioOnly() {
        downloaded(concertDownload)
        lastPlayed.mediaId = CONCERT_DOWNLOAD_ID

        callback(carConnected = false).onPlaybackResumption(session, ownApp, true).get()
        assertFalse(player.videoTrackDisabled, "no car: the phone's own playback keeps its video")

        callback(carConnected = true).onPlaybackResumption(session, ownApp, true).get()
        assertTrue(player.videoTrackDisabled)
        assertEquals(1, captionStops)
    }

    @Test
    fun aPlayPauseKeyWithNothingLoadedResumesTheLastDownload() {
        downloaded(concertDownload)
        lastPlayed.mediaId = CONCERT_DOWNLOAD_ID
        val library = callback(coldStart { throw IOException("offline") }, carConnected = true)

        assertTrue(library.onMediaButtonEvent(session, androidAuto, mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))

        assertEquals(CONCERT_DOWNLOAD_ID, player.currentMediaItem?.mediaId)
        assertTrue(player.playWhenReady)
        assertTrue(player.videoTrackDisabled)

        // With something loaded, the key is Media3's again: it pauses.
        assertFalse(library.onMediaButtonEvent(session, androidAuto, mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
    }

    @Test
    fun otherKeysAndAnEmptyHistoryAreLeftToMedia3() {
        downloaded(concertDownload)
        val playPause = mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        assertFalse(callback().onMediaButtonEvent(session, androidAuto, playPause), "nothing was ever played")

        lastPlayed.mediaId = CONCERT_DOWNLOAD_ID
        assertFalse(callback().onMediaButtonEvent(session, androidAuto, mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)))
        val release = mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP)
        assertFalse(callback().onMediaButtonEvent(session, androidAuto, release))
        assertEquals(0, player.mediaItemCount)
    }

    @Test
    fun aFeedThatCameUpEmptyReloadsWhenTheNetworkReturns() = runTest {
        val networkReturns = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var online = false
        val client = concertsClient { if (online) "$CONCERT_STREAM_URL | Night One" else throw IOException("offline") }
        val catalog = CarCatalog(
            client,
            concertsManifestUrl = { CONCERTS_MANIFEST_URL },
            publishedFeed = MutableStateFlow(emptyList()),
            networkReturns = networkReturns,
        )
        var changes = 0
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { catalog.changes.collect { changes++ } }

        assertEquals(emptyList(), catalog.events())
        online = true
        networkReturns.emit(Unit)
        assertEquals(1, changes, "the car is told to fetch the list again")
        assertEquals(listOf("Night One"), catalog.events().map { it.title })

        networkReturns.emit(Unit)
        assertEquals(1, changes, "a list that loaded is left alone")
        watcher.cancel()
        client.close()
    }

    @Test
    fun withNothingToListTheCarSaysWhenTheNextConcertIs() {
        val concerts = DueConcertServer()
        val catalog = concerts.catalog(now = START - 1.hours)

        val error = assertNotNull(carLists(CarMediaIds.ROOT, catalog).sessionError)

        val time = assertNotNull(upcomingNote(listOf(START), START - 1.hours, isLive = false)).next
        assertEquals("$time. Or connect to Discord on your phone to see members' events", error.message)
    }

    @Test
    fun withNoDateLeftTheCarOnlyAsksForTheConnection() {
        val error = assertNotNull(carLists(CarMediaIds.ROOT, DueConcertServer().catalog(now = START + 1.hours)).sessionError)

        assertEquals(CAR_NOTHING_TO_LIST_MESSAGE, error.message)
    }

    /** The empty list the car was given is cached for a day, so only a forced look finds the concert. */
    @Test
    fun aDueConcertReachesTheCarOnceItIsThere() = runTest {
        val concerts = DueConcertServer()
        val catalog = concerts.catalog(now = START)
        var changes = 0
        backgroundScope.launch { catalog.changes.collect { changes++ } }
        assertEquals(emptyList(), catalog.events())
        backgroundScope.launch { catalog.lookForDueConcerts(mayLook = { true }) }

        realTimeUntil { concerts.manifestLoads >= 3 }
        assertEquals(0, changes, "nothing new, so the car is left alone")

        concerts.manifest = "$CONCERT_STREAM_URL | Night One"
        realTimeUntil { changes == 1 }
        assertEquals(listOf("Night One"), catalog.events().map { it.title })
    }

    @Test
    fun theCarLooksForNoConcertUnlessOneIsDueAndACarIsThere() = runTest {
        val tooEarly = DueConcertServer()
        val nobodyThere = DueConcertServer()
        val gallerysFeed = DueConcertServer()
        backgroundScope.launch { tooEarly.catalog(now = START - 1.hours).lookForDueConcerts(mayLook = { true }) }
        backgroundScope.launch { nobodyThere.catalog(now = START).lookForDueConcerts(mayLook = { false }) }
        backgroundScope.launch { gallerysFeed.catalog(now = START, published = feed).lookForDueConcerts(mayLook = { true }) }

        repeat(5) {
            testScheduler.advanceTimeBy(1.minutes)
            withContext(Dispatchers.Default) { delay(20) }
        }

        assertEquals(listOf(0, 0, 0), listOf(tooEarly, nobodyThere, gallerysFeed).map { it.manifestLoads })
    }

    /** A token service with one concert date and, until [manifest] is set, no concert. */
    private class DueConcertServer {
        @Volatile var manifest = ""

        @Volatile var manifestLoads = 0
        private val client = HttpClient(
            MockEngine { request ->
                when (request.url.toString()) {
                    CONCERTS_MANIFEST_URL -> respond(manifest).also { manifestLoads++ }
                    CONCERT_STREAM_URL -> respond(VOD_PLAYLIST)
                    FeedConfig.upcomingConcertsUrl -> respond("""{"dates":["$START"]}""")
                    else -> respond("", HttpStatusCode.NotFound)
                }
            },
        )

        fun catalog(now: Instant, published: List<EventInfo> = emptyList()) = CarCatalog(
            client,
            concertsManifestUrl = { CONCERTS_MANIFEST_URL },
            publishedFeed = MutableStateFlow(published),
            clock = object : Clock {
                override fun now(): Instant = now
            },
        )
    }

    private suspend fun TestScope.realTimeUntil(condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            // The mock engine answers on a real thread, and the looks run on test time.
            withContext(Dispatchers.Default) { delay(10) }
            testScheduler.advanceTimeBy(1.minutes)
            testScheduler.runCurrent()
        }
        fail("nothing happened")
    }

    private fun mediaKey(keyCode: Int, action: Int = KeyEvent.ACTION_DOWN): Intent =
        Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, keyCode))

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

    private fun MediaBrowser.children(parentId: String): LibraryResult<ImmutableList<MediaItem>> =
        getChildren(parentId, 0, Int.MAX_VALUE, null).await()

    /** Serves [manifestBody] at [CONCERTS_MANIFEST_URL] and a VOD playlist at [CONCERT_STREAM_URL]. */
    private fun concertsClient(manifestBody: String) = concertsClient { manifestBody }

    private fun concertsClient(manifestBody: () -> String) = HttpClient(
        MockEngine { request ->
            when (request.url.toString()) {
                CONCERTS_MANIFEST_URL -> respond(manifestBody())
                CONCERT_STREAM_URL -> respond(VOD_PLAYLIST)
                else -> respond("", HttpStatusCode.NotFound)
            }
        },
    )

    private fun MediaBrowser.childIds(parentId: String): List<String>? = children(parentId).value?.map { it.mediaId }

    /** What Android Auto lists under [parentId], through a library with [catalog]. */
    private fun carLists(
        parentId: String,
        catalog: CarCatalog = CarCatalog(FailingHttpClient, publishedFeed = MutableStateFlow(feed)),
    ): LibraryResult<ImmutableList<MediaItem>> =
        callback(catalog).onGetChildren(session, androidAuto, parentId, 0, Int.MAX_VALUE, null).get()

    private fun LibraryResult<ImmutableList<MediaItem>>.ids(): List<String>? = value?.map { it.mediaId }

    /** A cold start: nothing published, so the car's feed is the concerts at [concertsManifestUrl]. */
    private fun coldStart(concertsManifestUrl: () -> String) =
        CarCatalog(FailingHttpClient, concertsManifestUrl = concertsManifestUrl, publishedFeed = MutableStateFlow(emptyList()))

    /** What Android Auto gets back when it plays the row [mediaId]. */
    private fun carPlays(mediaId: String, library: CarLibraryCallback = callback()): MediaItem =
        library.onAddMediaItems(session, androidAuto, mutableListOf(MediaItem.Builder().setMediaId(mediaId).build()))
            .get()
            .single()

    private fun downloaded(vararg states: EventDownloadState) {
        downloadStates = states.associateBy { it.eventNumber }
    }

    private fun unfinished(eventNumber: Int, state: DownloadStatus) = EventDownloadState(
        eventNumber = eventNumber,
        state = state,
        percent = 40f,
        streamUrl = "https://streams.example/live/event${eventNumber}_360p/playlist.m3u8",
        title = "Unfinished $eventNumber",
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
        val START: Instant = Instant.parse("2027-01-03T01:00:00Z")
        const val MEMBER_DOWNLOAD_URI = "https://streams.example/live/event15_360p/playlist.m3u8"
        const val CONCERT_DOWNLOAD_NUMBER = FeedConfig.CONCERT_EVENT_NUMBER_BASE + 2
        const val CONCERT_DOWNLOAD_ID = "download:1000002"
        const val CONCERT_DOWNLOAD_URI = "https://tokens.example/v1/concerts/relay/2/playlist.m3u8"

        /** A member's finished download, at the default 360p rendition. */
        val memberDownload = EventDownloadState(
            eventNumber = 15,
            state = DownloadStatus.COMPLETED,
            percent = 100f,
            streamUrl = MEMBER_DOWNLOAD_URI,
            title = "Autumn recital",
        )

        /** A public concert's finished download, in the concert range. */
        val concertDownload = EventDownloadState(
            eventNumber = CONCERT_DOWNLOAD_NUMBER,
            state = DownloadStatus.COMPLETED,
            percent = 100f,
            streamUrl = CONCERT_DOWNLOAD_URI,
            title = "Night Two",
        )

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
