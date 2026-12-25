package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ExtraVideoCatalog
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val HOST = "https://stream.example.com"
private const val EXTRAS_MANIFEST = "https://manifests.example/extras.txt"
private const val DEMO_MANIFEST = "https://manifests.example/demo.txt"
private const val POLICY_ENDPOINT = "https://tokens.example"

/**
 * What each account's feed is made of.
 *
 * Member/review addresses come from the policy service. Public concerts use a
 * separate manifest and never request that policy or probe numbered events.
 */
class VideoRepositoryTest {

    @AfterTest
    fun clearInjectedHost() {
        // FeedConfig.streamHost is MediaKitConfig's process-wide default, which
        // loadEvents assigns. Left set, it would leak into every later test.
        FeedConfig.streamHost = ""
    }

    @Test
    fun aMemberGetsTheNumberedEventsAndTheExtras() = runTest {
        val client = backend(streamHost = HOST, manifestUrl = EXTRAS_MANIFEST)

        val events = VideoRepository(client, policy(client)).loadEvents()

        assertEquals(2, events.size)
        assertEquals(1, events[0].eventNumber)
        assertEquals(ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE, events[1].eventNumber)
        assertEquals("Extra one", events[1].title)
    }

    @Test
    fun aReviewAccountWithNoHostGetsOnlyItsManifest() = runTest {
        val probes = mutableListOf<String>()
        val client = backend(streamHost = "", manifestUrl = DEMO_MANIFEST) { probes += it }

        val events = VideoRepository(client, policy(client)).loadEvents()

        assertEquals(1, events.size)
        assertEquals("Demo one", events[0].title)
        assertEquals("$HOST/demo/playlist.m3u8", events[0].streamUrl)
        assertFalse(
            probes.any { it.contains("/live/event") },
            "with no host there is no event URL to build, so nothing is even probed",
        )
    }

    @Test
    fun anAccountGivenNeitherAddressGetsAnEmptyFeed() = runTest {
        val client = backend(streamHost = "", manifestUrl = "")

        assertTrue(VideoRepository(client, policy(client)).loadEvents().isEmpty())
    }

    /**
     * The host is the SDK's process-wide default, which `getUrl` and the offline
     * fallback also build from. It has to track the account, including back to
     * empty — a stale host would outlive the session that was issued it.
     */
    @Test
    fun theIssuedHostIsPublishedToTheSdkAndClearedWhenThereIsNone() = runTest {
        val member = backend(streamHost = HOST, manifestUrl = EXTRAS_MANIFEST)
        VideoRepository(member, policy(member)).loadEvents()
        assertEquals(HOST, FeedConfig.streamHost)

        val reviewer = backend(streamHost = "", manifestUrl = DEMO_MANIFEST)
        VideoRepository(reviewer, policy(reviewer)).loadEvents()
        assertEquals("", FeedConfig.streamHost)
    }

    /**
     * The manifest body is cached inside the catalogue, so rebuilding one per load
     * would re-fetch it on every gallery open.
     */
    @Test
    fun theCataloguesAreReusedAcrossLoads() = runTest {
        var manifestFetches = 0
        val client = backend(HOST, EXTRAS_MANIFEST) { if (it == EXTRAS_MANIFEST) manifestFetches++ }
        val repo = VideoRepository(client, policy(client))

        repeat(3) { repo.loadEvents() }

        assertEquals(1, manifestFetches)
    }

    @Test
    fun aForcedRefreshRefetchesTheManifest() = runTest {
        var manifestFetches = 0
        val client = backend(HOST, EXTRAS_MANIFEST) { if (it == EXTRAS_MANIFEST) manifestFetches++ }
        val repo = VideoRepository(client, policy(client))

        repo.loadEvents()
        repo.loadEvents(forceRefresh = true)

        assertEquals(2, manifestFetches)
    }

    /**
     * One policy request per launch. The gallery the gate opens loads on the
     * gate's answer. A second request a moment later can land on another
     * `:server` machine, which asks Discord again, and Discord refuses a second
     * ask about one user that soon. Later reloads ask as before.
     */
    @Test
    fun theGalleryOpensOnTheGatesPolicyWithoutAskingAgain() = runTest {
        var policyRequests = 0
        val client = backend(HOST, EXTRAS_MANIFEST) {
            if (it.startsWith(POLICY_ENDPOINT)) policyRequests++
        }
        val policy = policy(client)
        val repo = VideoRepository(client, policy)

        // The landing gate admits the account...
        assertTrue(policy.fetch("a-token", handOver = true) is FeedPolicyResult.Resolved)
        // ...and the gallery it opens loads with a forced refresh.
        val events = repo.loadEvents(forceRefresh = true)

        assertEquals(listOf("Event 1", "Extra one"), events.map { it.title })
        assertEquals(1, policyRequests)

        repo.loadEvents(forceRefresh = true)
        assertEquals(2, policyRequests, "a pull to refresh asks the service again")
    }

    /**
     * An empty gallery would claim there is nothing to watch. A service that could
     * not answer has said no such thing, so this surfaces as the gallery's error
     * and its retry instead.
     */
    @Test
    fun anUnreachableServiceFailsRatherThanLookingLikeAnEmptyFeed() = runTest {
        val policy = FeedPolicyClient(
            httpClient = HttpClient(MockEngine { throw RuntimeException("connection reset") }),
            baseUrl = { POLICY_ENDPOINT },
            discordToken = { "a-token" },
        )
        val repo = VideoRepository(backend(HOST, EXTRAS_MANIFEST), policy)

        assertFailsWith<FeedUnavailableException> { repo.loadEvents() }
    }

    /** Nobody signed in yet: an empty feed, and nothing asked of the network. */
    @Test
    fun aSignedOutUserGetsAnEmptyFeedWithoutFailing() = runTest {
        val requests = mutableListOf<String>()
        val client = backend(HOST, EXTRAS_MANIFEST) { requests += it }
        val repo = VideoRepository(
            client,
            FeedPolicyClient(client, baseUrl = { POLICY_ENDPOINT }, discordToken = { "" }),
        )

        assertTrue(repo.loadEvents().isEmpty())
        assertTrue(requests.isEmpty())
    }

    /** A build with no policy endpoint has asked nothing, so it has nothing to report. */
    @Test
    fun aBuildWithNoEndpointGetsAnEmptyFeedWithoutFailing() = runTest {
        val requests = mutableListOf<String>()
        val client = backend(HOST, EXTRAS_MANIFEST) { requests += it }
        val repo = VideoRepository(
            client,
            FeedPolicyClient(client, baseUrl = { "" }, discordToken = { "a-token" }),
        )

        assertTrue(repo.loadEvents().isEmpty())
        assertTrue(requests.isEmpty())
    }

    /**
     * The gallery is reached only through a gate that admitted this token, so a
     * 403 here is news: the membership was withdrawn, or Discord no longer
     * accepts the token. An empty feed would read as "nothing to watch".
     */
    @Test
    fun aRefusedAccountFailsWithTheRefusalRatherThanAnEmptyFeed() = runTest {
        var refused = false
        val policy = FeedPolicyClient(
            httpClient = HttpClient(
                MockEngine {
                    if (refused) {
                        respond(content = "", status = HttpStatusCode.Forbidden)
                    } else {
                        json("""{"stream_host":"$HOST","manifest_url":"$EXTRAS_MANIFEST"}""")
                    }
                },
            ),
            baseUrl = { POLICY_ENDPOINT },
            discordToken = { "a-token" },
        )
        val repo = VideoRepository(backend(HOST, EXTRAS_MANIFEST), policy)
        repo.loadEvents()
        assertEquals(HOST, FeedConfig.streamHost)

        // Membership withdrawn mid-session: the next reload is refused.
        refused = true

        assertFailsWith<FeedRefusedException> { repo.loadEvents(forceRefresh = true) }
        assertEquals("", FeedConfig.streamHost, "the withdrawn host is not left behind")
    }

    @Test
    fun concertsLoadWithoutDiscordOrMemberEventProbes() = runTest {
        val requests = mutableListOf<String>()
        val client = backend(HOST, EXTRAS_MANIFEST) { requests += it }
        val repo = VideoRepository(client, policy(client))
        repo.feedSource = FeedSource.CONCERTS
        FeedConfig.streamHost = HOST

        val events = repo.loadEvents()

        assertEquals(listOf("Public concert"), events.map { it.title })
        assertEquals("$HOST/concert/playlist.m3u8", events.single().streamUrl)
        assertEquals(1_000_000, events.single().eventNumber)
        assertEquals("", FeedConfig.streamHost)
        assertFalse(requests.any { it.startsWith(POLICY_ENDPOINT) || it.contains("/live/event") })
    }

    @Test
    fun switchingBackToDiscordFetchesTheMemberPolicyAgain() = runTest {
        val client = backend(HOST, EXTRAS_MANIFEST)
        val repo = VideoRepository(client, policy(client))
        repo.feedSource = FeedSource.CONCERTS
        repo.loadEvents()

        repo.feedSource = FeedSource.DISCORD
        val events = repo.loadEvents(forceRefresh = true)

        assertEquals(listOf("Event 1", "Extra one"), events.map { it.title })
        assertEquals(HOST, FeedConfig.streamHost)
    }

    @Test
    fun refreshingConcertsRefetchesThePublicManifest() = runTest {
        var fetches = 0
        val client = backend(HOST, EXTRAS_MANIFEST) {
            if (it == FeedConfig.concertsManifestUrl) fetches++
        }
        val repo = VideoRepository(client, policy(client))
        repo.feedSource = FeedSource.CONCERTS

        repo.loadEvents()
        repo.loadEvents(forceRefresh = true)

        assertEquals(2, fetches)
    }

    /**
     * A refresh with no connection lists the concerts again from the manifest it has, but
     * can't ask how long they are. A downloaded one is recognised by its length.
     */
    @Test
    fun aRefreshWithNoConnectionKeepsTheLengthsOfTheConcerts() = runTest {
        var online = true
        val client = backend(HOST, EXTRAS_MANIFEST) { if (!online) throw RuntimeException("offline") }
        val repo = VideoRepository(client, policy(client))
        repo.feedSource = FeedSource.CONCERTS
        val loaded = repo.loadEvents()
        assertEquals(10_000, loaded.single().durationMs)

        online = false

        assertEquals(loaded, repo.loadEvents(forceRefresh = true))
    }

    /** The Concerts page starts loads by itself, and cancels one when another begins or the page closes. */
    @Test
    fun aCancelledRefreshForgetsNoLengths() = runTest {
        val recording = backend(HOST, EXTRAS_MANIFEST)
        val asked = CompletableDeferred<Unit>()
        var answer: suspend MockRequestHandleScope.(String) -> HttpResponseData = { text(recording.get(it).bodyAsText()) }
        val repo = VideoRepository(HttpClient(MockEngine { answer(it.url.toString()) }))
        repo.feedSource = FeedSource.CONCERTS
        val loaded = repo.loadEvents()
        assertEquals(10_000, loaded.single().durationMs)

        answer = { asked.complete(Unit); awaitCancellation() }
        val refresh = launch { repo.loadEvents(forceRefresh = true) }
        asked.await()
        refresh.cancelAndJoin()
        answer = { error("offline") }

        assertEquals(loaded, repo.loadEvents(forceRefresh = true))
    }

    /** "No events available" is for a list that was read and is empty, as between concerts. */
    @Test
    fun aConcertListThatCannotBeReadFailsRatherThanLookingEmpty() = runTest {
        val down: suspend MockRequestHandleScope.() -> HttpResponseData = { respond("", HttpStatusCode.BadGateway) }
        val offline: suspend MockRequestHandleScope.() -> HttpResponseData = { error("offline") }

        listOf(down, offline).forEach { answer ->
            listOf(false, true).forEach { forceRefresh ->
                assertFailsWith<ConcertsUnavailableException> { concerts(answer).loadEvents(forceRefresh) }
            }
        }
        assertTrue(concerts { text("\n") }.loadEvents().isEmpty())
    }

    /** What was true at the last look says nothing about now, unless there is still a concert to show. */
    @Test
    fun aFailedRefreshKeepsTheConcertsButNotAnEmptyList() = runTest {
        var list: String? = "\n"
        val repo = concerts { list?.let { text(it) } ?: respond("", HttpStatusCode.BadGateway) }
        assertTrue(repo.loadEvents(forceRefresh = true).isEmpty())

        list = null
        assertFailsWith<ConcertsUnavailableException> { repo.loadEvents(forceRefresh = true) }

        list = "$HOST/concert/playlist.m3u8 Public concert"
        assertEquals(1, repo.loadEvents(forceRefresh = true).size)
        list = null
        assertEquals(listOf("Public concert"), repo.loadEvents(forceRefresh = true).map { it.title })
    }

    /** Leaving Concerts while it loads must not end as an error, which the next feed would then show. */
    @Test
    fun aConcertLoadThatIsCancelledIsNotAFailure() = runTest {
        val asked = CompletableDeferred<Unit>()
        val repo = concerts { asked.complete(Unit); awaitCancellation() }
        var outcome: Throwable? = null
        val load = launch { outcome = runCatching { repo.loadEvents() }.exceptionOrNull() }
        asked.await()

        load.cancelAndJoin()

        assertTrue(outcome is CancellationException, "$outcome")
    }

    /** For members the list only adds to the events, so losing it is no reason to lose those. */
    @Test
    fun aMemberKeepsTheEventsWhenTheExtrasCannotBeRead() = runTest {
        val client = backend(HOST, manifestUrl = "$HOST/live/event404/no-such-list.txt")

        assertEquals(listOf("Event 1"), VideoRepository(client, policy(client)).loadEvents().map { it.title })
    }

    /** The public feed, with [list] answering for the list and one recording behind it. */
    private fun concerts(list: suspend MockRequestHandleScope.() -> HttpResponseData): VideoRepository {
        val recording = backend(HOST, EXTRAS_MANIFEST)
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                if (url == FeedConfig.concertsManifestUrl) list() else text(recording.get(url).bodyAsText())
            },
        )
        return VideoRepository(client).apply { feedSource = FeedSource.CONCERTS }
    }

    private fun policy(client: HttpClient) = FeedPolicyClient(
        httpClient = client,
        baseUrl = { POLICY_ENDPOINT },
        discordToken = { "a-token" },
    )

    /**
     * One engine standing in for everything the repository talks to: the policy
     * route, the manifests, and the Wowza playlists behind every URL in them.
     */
    private fun backend(
        streamHost: String,
        manifestUrl: String,
        onRequest: (String) -> Unit = {},
    ) = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                val url = request.url.toString()
                onRequest(url)
                when {
                    url.startsWith("$POLICY_ENDPOINT${FeedPolicyClient.FEED_POLICY_PATH}") ->
                        json("""{"stream_host":"$streamHost","manifest_url":"$manifestUrl"}""")
                    url == EXTRAS_MANIFEST -> text("$HOST/extra/playlist.m3u8 Extra one")
                    url == DEMO_MANIFEST -> text("$HOST/demo/playlist.m3u8 Demo one")
                    url == FeedConfig.concertsManifestUrl ->
                        text("$HOST/concert/playlist.m3u8 Public concert")
                    // Only event 1 exists; the rest 404 and drop out, as on the
                    // real server.
                    url.startsWith("$HOST/live/event1/") ||
                        url.substringBefore('?').endsWith("playlist.m3u8") &&
                        !url.contains("/live/event") ->
                        text("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000\nchunklist.m3u8\n")
                    url.substringBefore('?').endsWith("chunklist.m3u8") ->
                        text("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg1.ts\n#EXT-X-ENDLIST\n")
                    else -> respond(content = "", status = HttpStatusCode.NotFound)
                }
            }
        }
    }

    private fun MockRequestHandleScope.text(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/vnd.apple.mpegurl"),
    )

    private fun MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )
}
