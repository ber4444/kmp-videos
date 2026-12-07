package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventCatalog
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.MediaKitConfig
import io.ktor.client.HttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
) {

    var feedSource: FeedSource = FeedSource.DISCORD

    /**
     * The catalogues built for the last addresses the server issued, so repeat
     * loads reuse the SDK's probe cache and manifest cache instead of starting
     * cold on every gallery open. Rebuilt whenever an address changes, which
     * drops the previous account's cached results with it.
     */
    private var events: Pair<String, EventCatalog>? = null
    private var extras: Pair<String, ExtraVideoCatalog>? = null
    private val catalogLock = Mutex()

    /**
     * The full feed (event number, isLive, duration, title, stream URL): probed
     * events newest-first, then the manifest extras in manifest order.
     *
     * A failure to load the extras is swallowed — the manifest is a bolt-on, and
     * losing it should not take the events down with it. A failure to probe the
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
        val extraVideos = async {
            runCatching { extraCatalog(policy.manifestUrl)?.loadExtras(forceRefresh).orEmpty() }
                .getOrDefault(emptyList())
        }
        val loadedExtras = extraVideos.await()
        probed.await() + if (source == FeedSource.CONCERTS) loadedExtras.asConcerts() else loadedExtras
    }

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
     * rather than an empty grid that looks like "there is nothing to watch". Not
     * signed in yet, no endpoint configured, and an outright refusal all resolve
     * to an empty feed instead: none of them is a fault the user can retry away,
     * and a refusal has already been handled at the gate.
     */
    private suspend fun policy(): FeedPolicy {
        val client = policyClient ?: return FeedPolicy()
        client.takeIssued()?.let { return it }
        return when (val result = client.fetch()) {
            is FeedPolicyResult.Resolved -> result.policy
            is FeedPolicyResult.Absent ->
                if (result.reason == FeedPolicyAbsence.UNAVAILABLE) {
                    throw FeedUnavailableException()
                } else {
                    FeedPolicy()
                }
        }
    }

    private suspend fun eventCatalog(host: String): EventCatalog? = catalogLock.withLock {
        if (host.isBlank()) return@withLock null
        events?.takeIf { it.first == host }?.second
            ?: EventCatalog(httpClient, MediaKitConfig(host)).also { events = host to it }
    }

    private suspend fun extraCatalog(manifestUrl: String): ExtraVideoCatalog? = catalogLock.withLock {
        if (manifestUrl.isBlank()) return@withLock null
        extras?.takeIf { it.first == manifestUrl }?.second
            ?: ExtraVideoCatalog(httpClient = httpClient, manifestUrl = manifestUrl)
                .also { extras = manifestUrl to it }
    }
}

/**
 * The feed service could not be reached, so what this account may watch is
 * unknown.
 *
 * Distinct from an empty feed on purpose: the gallery renders this as a failure
 * with a retry, where an empty list would claim there is nothing to see.
 */
internal class FeedUnavailableException : Exception("Could not reach the feed service. Check your connection.")

/**
 * Renumbers a concert manifest's entries into the concert range.
 *
 * [ExtraVideoCatalog] numbers every manifest from the members' extras base, and
 * downloads and thumbnails are keyed by event number, so the public list has to move
 * into a range of its own.
 */
internal fun List<EventInfo>.asConcerts(): List<EventInfo> = map { event ->
    event.copy(
        eventNumber = FeedConfig.CONCERT_EVENT_NUMBER_BASE +
            event.eventNumber - ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE,
    )
}
