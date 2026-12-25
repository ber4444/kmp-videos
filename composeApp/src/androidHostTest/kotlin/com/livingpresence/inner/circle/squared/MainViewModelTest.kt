package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Tests [MainViewModel] state transitions: gallery visibility,
 * video loading + error paths.
 */
@OptIn(ExperimentalCoroutinesApi::class) // Dispatchers.setMain / UnconfinedTestDispatcher
class MainViewModelTest {

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        PublishedFeed.clear()
    }

    @Test
    fun init_loadsEventsAndPopulatesState() = runTest {
        val events = listOf(
            EventInfo(eventNumber = 3, isLive = false, durationMs = 10_000),
            EventInfo(eventNumber = 1, isLive = true, durationMs = 0),
        )
        val vm = MainViewModel(videoRepositoryWith(events))

        assertEquals(events, vm.uiState.value.availableEvents)
        assertFalse(vm.uiState.value.isLoadingVideos)
        assertNull(vm.uiState.value.videoLoadError)
        assertTrue(vm.uiState.value.isGalleryVisible)
    }
    
    @Test
    fun loadedFeedIsPublishedForTheCarAndClearedOnSignOut() = runTest {
        val events = listOf(EventInfo(eventNumber = 3, isLive = false, durationMs = 10_000))
        val vm = MainViewModel(videoRepositoryWith(events))

        assertEquals(events, PublishedFeed.events.value)

        vm.clearFeed()
        assertTrue(PublishedFeed.events.value.isEmpty())
    }

    @Test
    fun playVideo_hidesGallery() = runTest {
        val vm = MainViewModel(videoRepositoryWith(emptyList()))
        assertTrue(vm.uiState.value.isGalleryVisible)

        vm.playVideo(EventInfo(eventNumber = 1, isLive = false, durationMs = 0))
        assertFalse(vm.uiState.value.isGalleryVisible)
    }

    @Test
    fun ensureVideosLoaded_isIdempotentWhenAlreadyPopulated() = runTest {
        val events = listOf(EventInfo(eventNumber = 1, isLive = false, durationMs = 1_000))
        var loadCount = 0
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                loadCount++
                return events
            }
        }
        val vm = MainViewModel(repo) // triggers init -> ensureVideosLoaded

        vm.ensureVideosLoaded()
        vm.ensureVideosLoaded()
        vm.ensureVideosLoaded()

        // Idempotent: a non-empty cached list means subsequent calls are no-ops.
        assertEquals(1, loadCount)
    }

    @Test
    fun retryLoadingVideos_forcesRefresh() = runTest {
        val events = listOf(EventInfo(eventNumber = 1, isLive = false, durationMs = 1_000))
        var loadCount = 0
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                loadCount++
                return events
            }
        }
        val vm = MainViewModel(repo) // load 1

        vm.ensureVideosLoaded() // no-op
        vm.retryLoadingVideos() // load 2

        assertEquals(2, loadCount)
    }

    @Test
    fun clearFeed_dropsTheSignedOutAccountsEvents() = runTest {
        val events = listOf(EventInfo(eventNumber = 1, isLive = false, durationMs = 1_000))
        val vm = MainViewModel(videoRepositoryWith(events))
        assertEquals(events, vm.uiState.value.availableEvents)

        vm.clearFeed()

        assertEquals(emptyList(), vm.uiState.value.availableEvents)
        assertFalse(vm.uiState.value.isLoadingVideos)
        assertNull(vm.uiState.value.videoLoadError)
    }

    /**
     * The property that makes sign-out worth more than a UI gesture: a load that
     * was already in flight belongs to the account that just left, so it must not
     * be allowed to land in the next account's feed.
     */
    @Test
    fun clearFeed_cancelsALoadInFlightSoItCannotRepopulate() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                gate.await()
                return listOf(EventInfo(eventNumber = 1, isLive = false, durationMs = 1_000))
            }
        }
        val vm = MainViewModel(repo) // init starts a load, which parks on the gate
        assertTrue(vm.uiState.value.isLoadingVideos)

        vm.clearFeed()
        gate.complete(Unit)

        assertEquals(emptyList(), vm.uiState.value.availableEvents)
        assertFalse(vm.uiState.value.isLoadingVideos)
    }

    @Test
    fun selectingConcertsCancelsTheMemberLoadAndClearsItsTilesAndHost() = runTest {
        val memberLoad = CompletableDeferred<Unit>()
        val concertLoad = CompletableDeferred<Unit>()
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                val source = feedSource
                if (source == FeedSource.DISCORD) memberLoad.await() else concertLoad.await()
                return listOf(EventInfo(
                    eventNumber = if (source == FeedSource.DISCORD) 1 else 1_000_000,
                    isLive = false,
                    durationMs = 1_000,
                ))
            }
        }
        val vm = MainViewModel(repo)
        FeedConfig.streamHost = "https://members.example"

        vm.openFeed(FeedSource.CONCERTS)
        memberLoad.complete(Unit)

        assertEquals(FeedSource.CONCERTS, vm.uiState.value.feedSource)
        assertTrue(vm.uiState.value.availableEvents.isEmpty())
        assertEquals("", FeedConfig.streamHost)
        concertLoad.complete(Unit)
        assertEquals(listOf(1_000_000), vm.uiState.value.availableEvents.map { it.eventNumber })
    }

    @Test
    fun aRestoredConcertChoiceLoadsThePublicFeedImmediately() = runTest {
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> =
                if (feedSource == FeedSource.CONCERTS) {
                    listOf(EventInfo(eventNumber = 1_000_000, isLive = false, durationMs = 1_000))
                } else {
                    emptyList()
                }
        }

        val vm = MainViewModel(repo, initialFeedSource = FeedSource.CONCERTS)

        assertEquals(FeedSource.CONCERTS, vm.uiState.value.feedSource)
        assertEquals(listOf(1_000_000), vm.uiState.value.availableEvents.map { it.eventNumber })
    }

    @Test
    fun theNextConcertsDatesComeWithTheConcertsAndLeaveWithThem() = runTest {
        var dates: List<Instant>? = listOf(Instant.parse("2026-12-27T22:30:00Z"))
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> = emptyList()
            override suspend fun loadUpcomingConcerts(): List<Instant>? = dates
        }
        val vm = MainViewModel(repo)
        assertEquals(emptyList(), vm.uiState.value.upcomingConcerts, "the member feed has no such note")

        vm.openFeed(FeedSource.CONCERTS)
        assertEquals(dates, vm.uiState.value.upcomingConcerts)

        dates = null
        vm.retryLoadingVideos()
        assertEquals(1, vm.uiState.value.upcomingConcerts.size, "a failed refresh keeps the dates")

        vm.openFeed(FeedSource.DISCORD)
        assertEquals(emptyList(), vm.uiState.value.upcomingConcerts)
    }

    /** The note is an extra: the concerts show without waiting for it. */
    @Test
    fun aSlowAnswerAboutTheNextConcertsDoesNotHoldUpTheConcerts() = runTest {
        val answer = CompletableDeferred<List<Instant>>()
        val concert = EventInfo(eventNumber = 1_000_000, isLive = false, durationMs = 1_000)
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> = listOf(concert)
            override suspend fun loadUpcomingConcerts(): List<Instant> = answer.await()
        }

        val vm = MainViewModel(repo, initialFeedSource = FeedSource.CONCERTS)

        assertEquals(listOf(concert), vm.uiState.value.availableEvents)
        assertFalse(vm.uiState.value.isLoadingVideos)
        answer.complete(listOf(Instant.parse("2026-12-27T22:30:00Z")))
        assertEquals(1, vm.uiState.value.upcomingConcerts.size)
        assertEquals(listOf(concert), vm.uiState.value.availableEvents)
    }

    @Test
    fun aConcertThatHasStartedTurnsUpWithoutASpinner() = runTest {
        var concerts = emptyList<EventInfo>()
        var answer = CompletableDeferred(Unit)
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                answer.await()
                return concerts
            }
        }
        val vm = MainViewModel(repo, initialFeedSource = FeedSource.CONCERTS)
        val live = EventInfo(eventNumber = 1_000_000, isLive = true, durationMs = 0)
        concerts = listOf(live)
        answer = CompletableDeferred()

        vm.lookForNewConcerts()
        assertFalse(vm.uiState.value.isLoadingVideos)

        answer.complete(Unit)
        assertEquals(listOf(live), vm.uiState.value.availableEvents)
        assertEquals(listOf(live), PublishedFeed.events.value)
    }

    @Test
    fun lookingForAConcertThatFailsChangesNothing() = runTest {
        var fail = false
        val recording = EventInfo(eventNumber = 1_000_000, isLive = false, durationMs = 1_000)
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> =
                if (fail) error("offline") else listOf(recording)
        }
        val vm = MainViewModel(repo, initialFeedSource = FeedSource.CONCERTS)
        val before = vm.uiState.value

        fail = true
        vm.lookForNewConcerts()

        assertEquals(before, vm.uiState.value)
    }

    /** A refresh the viewer asked for is already on its way, and the member feed has no dates to wait for. */
    @Test
    fun nothingIsLookedForDuringALoadOrInTheMemberFeed() = runTest {
        var loads = 0
        val answer = CompletableDeferred<Unit>()
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                loads++
                if (feedSource == FeedSource.CONCERTS) answer.await()
                return emptyList()
            }
        }
        val vm = MainViewModel(repo)
        vm.lookForNewConcerts()
        assertEquals(1, loads)

        vm.openFeed(FeedSource.CONCERTS)
        vm.lookForNewConcerts()
        assertEquals(2, loads)
    }

    /** Someone who leaves while it is looked for must not find concerts in the feed they opened next. */
    @Test
    fun leavingTheConcertsEndsTheLooking() = runTest {
        var answer = CompletableDeferred(Unit)
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> {
                if (feedSource == FeedSource.DISCORD) return emptyList()
                answer.await()
                return listOf(EventInfo(eventNumber = 1_000_000, isLive = true, durationMs = 0))
            }
        }
        val vm = MainViewModel(repo, initialFeedSource = FeedSource.CONCERTS)
        answer = CompletableDeferred()
        vm.lookForNewConcerts()

        vm.openFeed(FeedSource.DISCORD)
        answer.complete(Unit)

        assertEquals(emptyList(), vm.uiState.value.availableEvents)
    }

    /**
     * Membership withdrawn mid-session: the reload is refused. The refusal is
     * reported as one, so the gallery can say so and offer the landing page, and
     * the tiles the account was shown while admitted go with it. A failed reload
     * otherwise keeps them, and the gallery draws its error only over an empty
     * grid, so leaving them would hide the refusal behind the old feed.
     */
    @Test
    fun aRefusedReloadDropsTheFeedAndReportsTheRefusal() = runTest {
        var refuse = false
        val events = listOf(EventInfo(eventNumber = 1, isLive = false, durationMs = 1_000))
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> =
                if (refuse) throw FeedRefusedException() else events
        }
        val vm = MainViewModel(repo)
        assertEquals(events, vm.uiState.value.availableEvents)
        assertEquals(events, PublishedFeed.events.value)

        refuse = true
        vm.retryLoadingVideos()

        assertTrue(vm.uiState.value.isFeedRefused)
        assertEquals(FeedRefusedException().message, vm.uiState.value.videoLoadError)
        assertTrue(vm.uiState.value.availableEvents.isEmpty())
        assertTrue(PublishedFeed.events.value.isEmpty(), "the car loses the feed too")

        // Readmitted (the membership came back): the refusal goes with the reload.
        refuse = false
        vm.retryLoadingVideos()
        assertFalse(vm.uiState.value.isFeedRefused)
        assertNull(vm.uiState.value.videoLoadError)
        assertEquals(events, vm.uiState.value.availableEvents)
    }

    /** A reload that could not reach the service keeps the feed it had. */
    @Test
    fun anUnreachableReloadKeepsTheFeed() = runTest {
        var fail = false
        val events = listOf(EventInfo(eventNumber = 1, isLive = false, durationMs = 1_000))
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> =
                if (fail) throw FeedUnavailableException() else events
        }
        val vm = MainViewModel(repo)

        fail = true
        vm.retryLoadingVideos()

        assertFalse(vm.uiState.value.isFeedRefused)
        assertEquals(FeedUnavailableException().message, vm.uiState.value.videoLoadError)
        assertEquals(events, vm.uiState.value.availableEvents)
    }

    /** An unreachable service is still the ordinary error, with its retry. */
    @Test
    fun anUnreachableFeedIsNotARefusal() = runTest {
        val repo = object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> =
                throw FeedUnavailableException()
        }
        val vm = MainViewModel(repo)

        assertFalse(vm.uiState.value.isFeedRefused)
        assertEquals(FeedUnavailableException().message, vm.uiState.value.videoLoadError)
    }

    @Test
    fun playingADownloadedConcertKeepsItsUrlWithoutARemoteFeed() = runTest {
        val vm = MainViewModel(videoRepositoryWith(emptyList()))
        val downloaded = EventInfo(
            eventNumber = 1_000_000,
            isLive = false,
            durationMs = 1_000,
            streamUrl = "https://public.example/live/event15_360p/playlist.m3u8?DVR",
        )

        vm.playVideo(downloaded)

        assertEquals(downloaded, vm.uiState.value.selectedEvent)
        assertTrue(vm.uiState.value.availableEvents.isEmpty())
    }

    private fun videoRepositoryWith(events: List<EventInfo>): VideoRepository =
        object : VideoRepository(FakeHttpClient) {
            override suspend fun loadEvents(forceRefresh: Boolean): List<EventInfo> = events
        }
}

/** A no-op Ktor client; the fake repo overrides loadEvents so it's never used. */
private val FakeHttpClient = io.ktor.client.HttpClient()
