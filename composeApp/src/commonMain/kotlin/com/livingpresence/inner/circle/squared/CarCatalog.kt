package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/** What the car says in place of an empty list. */
internal const val CAR_NOTHING_TO_LIST_MESSAGE: String = "Connect to Discord on your phone to see events"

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
) {
    private var concerts: Pair<String, ExtraVideoCatalog>? = null
    private val lock = Mutex()
    private val knownRecordings = KnownRecordings()

    /** Whether the last list [events] gave out was empty, as it is with no signal. */
    @Volatile private var cameUpEmpty = false

    /**
     * Emits when what [events] returns may have changed:
     * - The gallery published a different feed after collection started: sign-in,
     *   sign-out, or a refresh that changed the list. Any of these can switch between the
     *   feed and the public concerts.
     * - The network came back after an empty list. A car that connected with no signal was
     *   told there is nothing to list, and it would keep that for the whole connection.
     */
    val changes: Flow<Unit> = merge(
        publishedFeed.drop(1).map { },
        networkReturns.filter { cameUpEmpty },
    )

    /**
     * The published feed, or else the public concerts. Empty when neither has anything,
     * which includes a concerts manifest that could not be fetched with no copy cached:
     * [ExtraVideoCatalog] reports that as an empty list, not as a failure.
     */
    suspend fun events(): List<EventInfo> = load().also { cameUpEmpty = it.isEmpty() }

    private suspend fun load(): List<EventInfo> {
        publishedFeed.value.takeIf { it.isNotEmpty() }?.let { return it }
        val manifestUrl = concertsManifestUrl()
        if (manifestUrl.isBlank()) return emptyList()
        val catalog = lock.withLock {
            concerts?.takeIf { it.first == manifestUrl }?.second
                ?: ExtraVideoCatalog(httpClient = httpClient, manifestUrl = manifestUrl)
                    .also { concerts = manifestUrl to it }
        }
        return knownRecordings.fillIn(catalog.loadExtras()).asConcerts().also(onLoaded)
    }

    suspend fun find(eventNumber: Int): EventInfo? = events().firstOrNull { it.eventNumber == eventNumber }
}
