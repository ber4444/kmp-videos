package com.livingpresence.inner.circle.squared

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.livingpresence.mediakit.EventInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Instant

private const val DEFAULT_VIDEO_LOAD_ERROR = "Unable to load videos"

internal data class MainUiState(
    val isGalleryVisible: Boolean = true,
    val feedSource: FeedSource = FeedSource.DISCORD,
    val selectedEvent: EventInfo? = null,
    val availableEvents: List<EventInfo> = emptyList(),
    val isLoadingVideos: Boolean = false,
    val videoLoadError: String? = null,
    /**
     * [videoLoadError] is the feed service refusing this account. The gallery
     * then offers the landing page rather than a retry, and does not cover the
     * refusal with downloads.
     */
    val isFeedRefused: Boolean = false,
    /** When the next concerts start. Always empty for the member feed. */
    val upcomingConcerts: List<Instant> = emptyList(),
)

internal class MainViewModel(
    private val videoRepository: VideoRepository,
    initialFeedSource: FeedSource = FeedSource.DISCORD,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MainUiState(feedSource = initialFeedSource))
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    /** The load in flight, so a forced refresh can supersede it. */
    private var loadJob: Job? = null

    /** The request for the next concerts' dates, apart from [loadJob] so neither waits for the other. */
    private var upcomingJob: Job? = null

    init {
        videoRepository.feedSource = initialFeedSource
        ensureVideosLoaded()
    }

    /** Select a feed without showing tiles or accepting loads from the previous one. */
    fun openFeed(source: FeedSource) {
        clearFeed()
        videoRepository.feedSource = source
        _uiState.update { it.copy(feedSource = source) }
        retryLoadingVideos()
    }

    fun retryLoadingVideos() {
        loadVideos(forceRefresh = true)
    }

    /**
     * Ensures the available-events list has been fetched at least once. Idempotent —
     * a no-op when a non-empty list is already cached or a load is in flight.
     */
    fun ensureVideosLoaded() {
        loadVideos()
    }

    /**
     * Loads the concerts again without anyone having asked: no spinner, and a failure
     * leaves everything as it was. For the member feed it does nothing.
     */
    fun lookForNewConcerts() {
        val state = _uiState.value
        if (state.feedSource != FeedSource.CONCERTS || state.isLoadingVideos) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val events = try {
                videoRepository.loadEvents(forceRefresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            showEvents(events)
        }
    }

    fun playVideo(event: EventInfo) {
        _uiState.update { it.copy(isGalleryVisible = false, selectedEvent = event) }
    }

    /**
     * Drops the feed on sign-out, so the next account never sees the last one's.
     *
     * [loadVideos] deliberately keeps [MainUiState.availableEvents] until a reload
     * succeeds — a refresh should not blank the grid it is refreshing — which is
     * exactly wrong across a change of account: the reload the landing screen
     * fires on connect would draw the previous account's tiles behind the new
     * account's spinner. Whose feed is on screen is not a cosmetic question here,
     * since a review account and a member are shown different catalogues.
     *
     * Any load in flight is cancelled for the same reason: its result was fetched
     * for the account that is leaving.
     */
    fun clearFeed() {
        loadJob?.cancel()
        loadJob = null
        upcomingJob?.cancel()
        upcomingJob = null
        videoRepository.feedSource = FeedSource.DISCORD
        FeedConfig.streamHost = ""
        PublishedFeed.clear()
        _uiState.value = MainUiState()
    }

    /** Refreshes the next concerts' dates. A failure keeps the ones already shown. */
    private fun loadUpcomingConcerts() {
        upcomingJob?.cancel()
        if (_uiState.value.feedSource != FeedSource.CONCERTS) return
        upcomingJob = viewModelScope.launch {
            val dates = videoRepository.loadUpcomingConcerts() ?: return@launch
            _uiState.update { it.copy(upcomingConcerts = dates) }
        }
    }

    private fun loadVideos(forceRefresh: Boolean = false) {
        val currentState = _uiState.value
        if (!forceRefresh && (currentState.isLoadingVideos || currentState.availableEvents.isNotEmpty())) {
            return
        }

        // A forced refresh replaces whatever is in flight rather than deferring to
        // it. Returning early here would drop the reload the landing screen fires
        // on connect whenever the first load has not finished yet — leaving a
        // just-connected account looking at the feed built before anyone was
        // signed in, which for a restricted account is the wrong feed entirely.
        loadJob?.cancel()
        loadUpcomingConcerts()

        _uiState.update {
            it.copy(
                isLoadingVideos = true,
                videoLoadError = null,
                isFeedRefused = false,
            )
        }

        loadJob = viewModelScope.launch {
            // Pass the flag through: a pull-to-refresh has to bypass the SDK's
            // caches (event probes, and the extras manifest's day-long TTL), or
            // it redraws the same list it already had.
            runCatching { videoRepository.loadEvents(forceRefresh) }
                .onSuccess(::showEvents)
                .onFailure { error ->
                    // A cancellation is this method superseding itself; the load
                    // that replaced it owns the state from here.
                    if (error is CancellationException) return@launch
                    val refused = error is FeedRefusedException
                    // A refusal usually arrives on a reload, over the tiles the
                    // account was shown while it was admitted. Those are not its
                    // feed any more, here or on a car's screen, and while they
                    // were drawn the gallery would not show the refusal at all.
                    if (refused) PublishedFeed.clear()
                    _uiState.update {
                        it.copy(
                            availableEvents = if (refused) emptyList() else it.availableEvents,
                            isLoadingVideos = false,
                            videoLoadError = error.message ?: DEFAULT_VIDEO_LOAD_ERROR,
                            isFeedRefused = refused,
                        )
                    }
                }
        }
    }

    private fun showEvents(events: List<EventInfo>) {
        PublishedFeed.publish(events)
        _uiState.update {
            it.copy(availableEvents = events, isLoadingVideos = false, videoLoadError = null)
        }
    }
}
