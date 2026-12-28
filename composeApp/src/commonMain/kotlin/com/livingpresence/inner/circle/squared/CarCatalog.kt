package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the car says in place of an empty list, when it knows of no date to wait for. */
internal const val CAR_NOTHING_TO_LIST_MESSAGE: String = "Connect to Discord on your phone to see events"

/** What follows the next concert's time in [CarCatalog.nothingToList]. */
private const val CAR_OR_CONNECT = "Or connect to Discord on your phone to see members' events"

/** How long the dates are good for. `:server` reads them once an hour too. */
private val DATES_TTL = 1.hours

/** What the car lists in place of an empty feed: a line, and a smaller one under it. */
internal data class CarNote(val title: String, val subtitle: String? = null)

/** How long the car's empty feed waits for the dates, before it says only how to sign in. */
private val DATES_WAIT = 2.seconds

/**
 * What the car may list: the feed the gallery last loaded, or the public concerts when
 * the process has none, as when Android Auto starts the app cold. Android Auto and CarPlay
 * share it.
 *
 * It never loads the member feed itself. Whether this process is signed in is the
 * gallery's question, and [PublishedFeed] carries its answer; loading through
 * [VideoRepository] here would also overwrite the process-wide stream host.
 */
internal class CarCatalog(
    private val httpClient: HttpClient,
    private val concertsManifestUrl: () -> String = { FeedConfig.concertsManifestUrl },
    private val publishedFeed: StateFlow<List<EventInfo>> = PublishedFeed.events,
    /** Emits when the phone gets a working network. See [networkReturns]. */
    private val networkReturns: Flow<Unit> = emptyFlow(),
    /** Told of the concerts this loads itself: a download may be out of date. */
    private val onLoaded: (List<EventInfo>) -> Unit = PublishedFeed::noteLoaded,
    private val clock: Clock = Clock.System,
) {
    private var concerts: Pair<String, ExtraVideoCatalog>? = null
    private val lock = Mutex()
    private val knownRecordings = KnownRecordings()

    /** Whether the last list [events] gave out was empty, as it is with no signal. */
    @Volatile private var cameUpEmpty = false

    /** The concerts this last loaded itself. */
    @Volatile private var listed: List<EventInfo> = emptyList()

    @Volatile private var dates: List<Instant> = emptyList()

    @Volatile private var datesReadAt: Instant? = null

    /** Emits when [lookForDueConcerts] found a list unlike the one it had. */
    private val found = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Emits when what [events] returns may have changed:
     * - The gallery published a different feed after collection started: sign-in,
     *   sign-out, or a refresh that changed the list. Any of these can switch between the
     *   feed and the public concerts.
     * - The network came back after an empty list. A car that connected with no signal was
     *   told there is nothing to list, and it would keep that for the whole connection.
     * - [lookForDueConcerts] found a concert that has started.
     */
    val changes: Flow<Unit> = merge(
        publishedFeed.drop(1).map { },
        networkReturns.filter { cameUpEmpty },
        found,
    )

    /**
     * The published feed, or else the public concerts. Empty when neither has anything,
     * which includes a concerts manifest that could not be fetched with no copy cached:
     * [ExtraVideoCatalog] reports that as an empty list, not as a failure.
     */
    suspend fun events(): List<EventInfo> = load().also { cameUpEmpty = it.isEmpty() }

    private suspend fun load(): List<EventInfo> {
        publishedFeed.value.takeIf { it.isNotEmpty() }?.let { return it }
        return loadConcerts(forceRefresh = false)
    }

    private suspend fun loadConcerts(forceRefresh: Boolean): List<EventInfo> {
        val manifestUrl = concertsManifestUrl()
        if (manifestUrl.isBlank()) return emptyList()
        val catalog = lock.withLock {
            concerts?.takeIf { it.first == manifestUrl }?.second
                ?: ExtraVideoCatalog(httpClient = httpClient, manifestUrl = manifestUrl)
                    .also { concerts = manifestUrl to it }
        }
        return knownRecordings.fillIn(catalog.loadExtras(forceRefresh)).asConcerts().also {
            listed = it
            onLoaded(it)
        }
    }

    /**
     * What to say when [events] is empty: when the next concert is, as the Concerts page
     * says it, or only how to sign in when that isn't known.
     */
    suspend fun nothingToList(): CarNote {
        withTimeoutOrNull(DATES_WAIT) { refreshDates() }
        val note = upcomingNote(dates, clock.now(), isLive = false) ?: return CarNote(CAR_NOTHING_TO_LIST_MESSAGE)
        return CarNote(note.next, CAR_OR_CONNECT)
    }

    /**
     * Looks for a concert that should be starting, once a minute until one is live: what
     * [LookForDueConcert] does for the Concerts page. Runs until cancelled.
     *
     * The list has to be fetched anew, as an empty one is otherwise kept for a day like any
     * other. Only while the car lists the concerts this loads itself: a feed the gallery
     * published is the gallery's to refresh.
     *
     * @param mayLook Whether a car is there to be told, and nothing is playing whose
     *   connection the look would share.
     */
    suspend fun lookForDueConcerts(mayLook: () -> Boolean) {
        while (true) {
            if (publishedFeed.value.isEmpty() && mayLook()) look()
            delay(1.minutes)
        }
    }

    private suspend fun look() {
        refreshDates()
        val before = listed
        if (before.any { it.isLive } || !isConcertDue(dates, clock.now())) return
        val after = try {
            loadConcerts(forceRefresh = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        // Not on every look: each change makes the car reload its list.
        if (after.map { it.streamUrl to it.isLive } != before.map { it.streamUrl to it.isLive }) found.tryEmit(Unit)
    }

    /** Reads the dates again once they are old. A failure keeps the ones there are. */
    private suspend fun refreshDates() {
        val readAt = datesReadAt
        if (readAt != null && clock.now() - readAt < DATES_TTL) return
        dates = httpClient.loadUpcomingConcerts() ?: return
        datesReadAt = clock.now()
    }

    suspend fun find(eventNumber: Int): EventInfo? = events().firstOrNull { it.eventNumber == eventNumber }
}
