package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventCatalog
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.InMemoryManifestStore
import com.livingpresence.mediakit.ManifestStore
import com.livingpresence.mediakit.MediaKitConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/**
 * Adapter that exposes the feed to the app's ViewModel: the numbered events from
 * the `:mediakit` SDK's [EventCatalog], followed by the extra videos listed in a
 * remote manifest ([ExtraVideoCatalog]).
 *
 * The actual probing (parallel fetch, 404 exclusion, live/duration metadata
 * extraction via playlist inspection) lives in the SDK. This wrapper keeps the
 * app's [MainViewModel] decoupled from the SDK's HTTP client wiring.
 *
 * ## Where the feed comes from
 * [FeedSource.DISCORD] gets its addresses from the authenticated policy service.
 * [FeedSource.CONCERTS] uses only the public manifest, with no membership request
 * or numbered-event probes. Choosing it is explicit, never a fallback for a
 * refused Discord login.
 */
internal open class VideoRepository(
    private val httpClient: HttpClient,
    private val policyClient: FeedPolicyClient? = null,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {

    var feedSource: FeedSource = FeedSource.DISCORD

    /**
     * The catalogues built for the last addresses the server issued, so repeat
     * loads reuse the SDK's probe cache and manifest cache instead of starting
     * cold on every gallery open. Rebuilt whenever an address changes, which
     * drops the previous account's cached results with it.
     */
    private var events: Pair<String, EventCatalog>? = null
    private var extras: Extras? = null
    private val catalogLock = Mutex()
    private val knownRecordings = KnownRecordings()

    /** A manifest's catalogue, with the store it keeps the list in: see [loadExtras]. */
    private class Extras(val manifestUrl: String, val catalog: ExtraVideoCatalog, val store: ManifestStore)

    /**
     * The full feed (event number, isLive, duration, title, stream URL): probed
     * events newest-first, then the manifest extras in manifest order.
     *
     * A failure to load the members' extras is swallowed — the manifest is a bolt-on,
     * and losing it should not take the events down with it. For the concerts the
     * manifest is all there is, so there it throws. A failure to probe the
     * events still propagates, so the gallery can offer its retry, as does a
     * policy the service could not answer for.
     *
     * @param forceRefresh Bypass both caches (event probes and manifest body).
     */
    open suspend fun loadEvents(forceRefresh: Boolean = false): List<EventInfo> = coroutineScope {
        val source = feedSource
        val policy = if (source == FeedSource.CONCERTS) {
            FeedPolicy(manifestUrl = FeedConfig.concertsManifestUrl)
        } else {
            policy()
        }
        // The SDK's global backs getUrl() and the offline fallback's URL rebuild,
        // so it has to track whatever this account was issued — including being
        // cleared back to empty when the account has no host.
        FeedConfig.streamHost = policy.streamHost

        val probed = async { eventCatalog(policy.streamHost)?.loadEvents(forceRefresh).orEmpty() }
        val extraVideos = async { loadExtras(policy.manifestUrl, forceRefresh) }
        // After the await, which a cancelled load doesn't get past: loadExtras answers it
        // with an empty list, and that would make every known length forgotten.
        val loadedExtras = extraVideos.await()?.let(knownRecordings::fillIn)
        if (source == FeedSource.CONCERTS) {
            loadedExtras?.asConcerts() ?: throw ConcertsUnavailableException()
        } else {
            probed.await() + loadedExtras.orEmpty()
        }
    }

    /**
     * The videos the manifest lists, or null when there are none to show because it
     * could not be read, which is not the same as an empty list.
     *
     * [ExtraVideoCatalog] doesn't tell the two apart: it answers a failed fetch with the
     * list it had, or with nothing. It stores every list it reads, though, so one that
     * is still the old one after a refresh was not read. An older list that does have
     * videos is still worth showing.
     */
    private suspend fun loadExtras(manifestUrl: String, forceRefresh: Boolean): List<EventInfo>? {
        val extras = extrasFrom(manifestUrl) ?: return emptyList()
        val before = extras.store.read()
        val videos = runCatching { extras.catalog.loadExtras(forceRefresh) }.getOrDefault(emptyList())
        val after = extras.store.read()
        val wasRead = after != null && (!forceRefresh || after !== before)
        return videos.takeIf { it.isNotEmpty() || wasRead }
    }

    /**
     * When the next concerts start, or null when that could not be read. Never throws:
     * the dates are a note beside the concerts, and must not cost anyone the concerts.
     */
    open suspend fun loadUpcomingConcerts(): List<Instant>? = runCatching {
        val response = httpClient.get(FeedConfig.upcomingConcertsUrl)
        if (response.status.isSuccess()) {
            json.decodeFromString<UpcomingConcertDates>(response.bodyAsText()).instants()
        } else {
            null
        }
    }.getOrNull()

    /** Just the event numbers, for any call site that still needs them. */
    open suspend fun getAvailableVideos(): List<Int> = loadEvents().map { it.eventNumber }

    /**
     * This account's feed addresses.
     *
     * The first load after the landing gate admits an account uses the policy the
     * gate was just issued, rather than asking the service a second time within
     * a second (see [FeedPolicyClient.takeIssued]). Later loads ask.
     *
     * An unreachable service throws, so the gallery shows its error and its retry
     * rather than an empty grid that looks like "there is nothing to watch". So
     * does a refusal: the gallery is only reached through a gate that admitted
     * this token, so a 403 here means that has changed since (membership
     * withdrawn mid-session, or a token Discord now rejects), and an empty grid
     * would hide it. Not signed in yet and no endpoint configured resolve to an
     * empty feed: nothing was asked, so there is nothing to report.
     */
    private suspend fun policy(): FeedPolicy {
        val client = policyClient ?: return FeedPolicy()
        client.takeIssued()?.let { return it }
        return when (val result = client.fetch()) {
            is FeedPolicyResult.Resolved -> result.policy
            is FeedPolicyResult.Absent -> when (result.reason) {
                FeedPolicyAbsence.UNAVAILABLE -> throw FeedUnavailableException()
                FeedPolicyAbsence.REFUSED -> {
                    // The host this account was issued is no longer its to build
                    // URLs from; see loadEvents for why the global tracks it.
                    FeedConfig.streamHost = ""
                    throw FeedRefusedException()
                }
                FeedPolicyAbsence.NOT_APPLICABLE -> FeedPolicy()
            }
        }
    }

    private suspend fun eventCatalog(host: String): EventCatalog? = catalogLock.withLock {
        if (host.isBlank()) return@withLock null
        events?.takeIf { it.first == host }?.second
            ?: EventCatalog(httpClient, MediaKitConfig(host)).also { events = host to it }
    }

    private suspend fun extrasFrom(manifestUrl: String): Extras? = catalogLock.withLock {
        if (manifestUrl.isBlank()) return@withLock null
        extras?.takeIf { it.manifestUrl == manifestUrl } ?: InMemoryManifestStore().let { store ->
            Extras(manifestUrl, ExtraVideoCatalog(httpClient, manifestUrl, store), store).also { extras = it }
        }
    }
}

/**
 * The list of concerts could not be read, so whether there are any is unknown. As with
 * [FeedUnavailableException], an empty list would claim there is nothing to see.
 */
internal class ConcertsUnavailableException : Exception("Could not load the concerts. Check your connection.")

/**
 * The feed service could not be reached, so what this account may watch is
 * unknown.
 *
 * Distinct from an empty feed on purpose: the gallery renders this as a failure
 * with a retry, where an empty list would claim there is nothing to see.
 */
internal class FeedUnavailableException : Exception("Could not reach the feed service. Check your connection.")

/**
 * The feed service refused this account's token after the landing gate admitted
 * it.
 *
 * Not retryable from the gallery: since `:server` answers 403 only for a real
 * refusal, asking again gets the same answer. The landing page is where this
 * gets resolved. It refreshes the stored session and asks again, and either
 * admits the account (a token that had merely expired), says it is not on Apollo
 * and clears the session, or offers a fresh sign-in.
 */
internal class FeedRefusedException :
    Exception("This Discord account is no longer admitted to the member feed.")

/**
 * Renumbers a concert manifest's entries into the concert range.
 *
 * [ExtraVideoCatalog] numbers every manifest from the members' extras base, and a
 * download's number says whose it is ([visibleIn]), so the public list has to move into
 * a range of its own. The number is the entry's place in the list as it was served, and
 * the next concert may get the same one: see [downloadOf].
 */
internal fun List<EventInfo>.asConcerts(): List<EventInfo> = map { event ->
    event.copy(
        eventNumber = FeedConfig.CONCERT_EVENT_NUMBER_BASE +
            event.eventNumber - ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE,
    )
}
