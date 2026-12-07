package com.livingpresence.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.slf4j.LoggerFactory

private const val REVIEWER_ID = "100000000000000001"
private const val MEMBER_ID = "200000000000000002"
private const val REVIEWER_TOKEN = "reviewer-token"
private const val MEMBER_TOKEN = "member-token"

/**
 * Who is told where the videos are.
 *
 * This route *is* the Apollo membership check, so the properties worth pinning
 * are about disclosure rather than display: a non-member must not learn the
 * stream host, and a review account must not learn it either — being confined to
 * the demo list has to mean the numbered events are unreachable, not merely
 * unlisted.
 */
class FeedPolicyRouteTest {

    @Test
    fun anApolloMemberIsGivenTheStreamHostAndTheExtrasManifest() = testApplication {
        application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord())) }

        val body = get(token = MEMBER_TOKEN).let {
            assertEquals(HttpStatusCode.OK, it.status)
            it.bodyAsText()
        }

        assertTrue(body.contains(TEST_STREAM_HOST))
        assertTrue(body.contains(EXTRAS_MANIFEST_URL))
    }

    @Test
    fun aReviewAccountIsGivenTheDemoManifestAndNoStreamHost() = testApplication {
        application {
            module(
                testConfig(),
                httpClient = unusedSoniox(),
                feedPolicy = resolver(discord(), reviewersAllowed = true),
            )
        }

        val response = get(token = REVIEWER_TOKEN)

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains(DEMO_MANIFEST_URL))
        assertFalse(
            response.bodyAsText().contains(TEST_STREAM_HOST),
            "without the host the numbered events are unreachable, not merely unlisted",
        )
        assertFalse(response.bodyAsText().contains(EXTRAS_MANIFEST_URL))
    }

    /**
     * The review account is not on Apollo — that is the whole reason the allowlist
     * exists, and without it this request is the [aNonMemberIsRefused] case.
     */
    @Test
    fun aReviewAccountIsLetInWithoutBeingAnApolloMember() = testApplication {
        val calls = mutableListOf<HttpRequestData>()
        application {
            module(
                testConfig(),
                httpClient = unusedSoniox(),
                feedPolicy = resolver(
                    discord(memberOf = { emptyList() }, captured = calls),
                    reviewersAllowed = true,
                ),
            )
        }

        assertEquals(HttpStatusCode.OK, get(token = REVIEWER_TOKEN).status)
        assertTrue(
            calls.none { it.url.encodedPath.endsWith("/guilds") },
            "the allowlist decides on its own; joining Apollo later must not change the answer",
        )
    }

    @Test
    fun aNonMemberIsRefused() = testApplication {
        application {
            module(
                testConfig(),
                httpClient = unusedSoniox(),
                feedPolicy = resolver(discord(memberOf = { listOf("111") })),
            )
        }

        val response = get(token = "outsider-token")

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertFalse(
            response.bodyAsText().contains(TEST_STREAM_HOST),
            "a refusal must not leak the address it is refusing access to",
        )
    }

    @Test
    fun aRequestWithNoTokenIsRefusedWithoutCallingDiscord() = testApplication {
        val calls = mutableListOf<HttpRequestData>()
        application {
            module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord(captured = calls)))
        }

        val response = client.get(FEED_POLICY_PATH) { header("Fly-Client-IP", "1.1.1.1") }

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(calls.isEmpty(), "no token is answerable here; Discord should not be asked")
    }

    /**
     * A named review account with no manifest behind it is a half-applied config.
     * Falling through to the membership check would refuse them here anyway — but
     * a deployment that *had* put them on Apollo would then hand over the host and
     * the real catalogue, which is the opposite of what naming them meant.
     */
    @Test
    fun aReviewAccountWithNoDemoManifestIsRefusedRatherThanGivenTheRealFeed() = testApplication {
        application {
            module(
                testConfig(),
                httpClient = unusedSoniox(),
                feedPolicy = DiscordFeedPolicyResolver(
                    httpClient = discord(memberOf = { listOf(TEST_GUILD_ID) }),
                    guildId = TEST_GUILD_ID,
                    streamHost = TEST_STREAM_HOST,
                    extraVideosUrl = EXTRAS_MANIFEST_URL,
                    testUserIds = setOf(REVIEWER_ID),
                    demoVideosUrl = "",
                ),
            )
        }

        assertEquals(HttpStatusCode.Forbidden, get(token = REVIEWER_TOKEN).status)
    }

    /**
     * Fails closed, but says why: a 503 is "ask again", which the app answers by
     * keeping the member's session and offering a retry. A 403 here would sign
     * them out at the gate, or show them an empty feed in the gallery.
     */
    @Test
    fun aDiscordOutageGrantsNothingAndIsNotReportedAsARefusal() = testApplication {
        val discord = HttpClient(MockEngine { throw RuntimeException("connection reset") })
        application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord)) }

        val response = get(token = MEMBER_TOKEN)

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertFalse(response.bodyAsText().contains(TEST_STREAM_HOST))
    }

    @Test
    fun aDiscordServerErrorGrantsNothingAndIsNotReportedAsARefusal() = testApplication {
        val discord = HttpClient(
            MockEngine { respond(ByteReadChannel(""), HttpStatusCode.BadGateway) },
        )
        application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord)) }

        val response = get(token = MEMBER_TOKEN)

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertFalse(response.bodyAsText().contains(TEST_STREAM_HOST))
    }

    /** An outage is not remembered: the first ask after Discord recovers is answered. */
    @Test
    fun anOutageIsNotCached() = testApplication {
        var discordUp = false
        val discord = discord(
            memberOf = {
                if (!discordUp) throw RuntimeException("connection reset")
                listOf(TEST_GUILD_ID)
            },
        )
        application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord)) }

        assertEquals(HttpStatusCode.ServiceUnavailable, get(token = MEMBER_TOKEN).status)
        discordUp = true
        assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status)
    }

    @Test
    fun anExpiredTokenIsRefused() = testApplication {
        val discord = HttpClient(
            MockEngine {
                respond(
                    content = ByteReadChannel(""),
                    status = HttpStatusCode.Unauthorized,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord)) }

        assertEquals(HttpStatusCode.Forbidden, get(token = "stale-token").status)
    }

    @Test
    fun repeatedRequestsCostOneRoundOfDiscordCalls() = testApplication {
        // The gallery reloads on every launch and every pull to refresh; uncached,
        // one viewer would be a stream of Discord calls.
        val calls = mutableListOf<HttpRequestData>()
        application {
            module(testConfig(), httpClient = unusedSoniox(), feedPolicy = resolver(discord(captured = calls)))
        }

        repeat(4) { assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status) }

        assertEquals(2, calls.size, "one /users/@me and one /users/@me/guilds, then the cache")
    }

    @Test
    fun theCacheDoesNotConfuseOneAccountForAnother() = testApplication {
        application {
            module(
                testConfig(),
                httpClient = unusedSoniox(),
                feedPolicy = resolver(discord(), reviewersAllowed = true),
            )
        }

        assertTrue(get(token = MEMBER_TOKEN).bodyAsText().contains(TEST_STREAM_HOST))
        assertFalse(get(token = REVIEWER_TOKEN).bodyAsText().contains(TEST_STREAM_HOST))
        assertTrue(get(token = MEMBER_TOKEN).bodyAsText().contains(TEST_STREAM_HOST))
    }

    @Test
    fun aRevokedMembershipIsRecheckedOnceTheCacheExpires() = testApplication {
        var memberOf = listOf(TEST_GUILD_ID)
        var now = 0L
        application {
            module(
                testConfig(),
                httpClient = unusedSoniox(),
                feedPolicy = DiscordFeedPolicyResolver(
                    httpClient = discord(memberOf = { memberOf }),
                    guildId = TEST_GUILD_ID,
                    streamHost = TEST_STREAM_HOST,
                    extraVideosUrl = EXTRAS_MANIFEST_URL,
                    testUserIds = emptySet(),
                    demoVideosUrl = "",
                    nowMs = { now },
                ),
            )
        }

        assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status)
        memberOf = emptyList()
        assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status, "still cached")

        now += DiscordFeedPolicyResolver.CACHE_TTL_MS + 1
        assertEquals(HttpStatusCode.Forbidden, get(token = MEMBER_TOKEN).status)
    }

    /**
     * The 2026-12-06 incident. With a second Fly machine up, one launch's two
     * policy requests landed on different machines. Neither had the other's
     * cache, so both asked Discord about the same token within a second, and
     * Discord rate-limited the second ask. That 429 came back to the member as a
     * refusal, and the gallery showed an empty feed.
     */
    @Test
    fun aMemberIsGrantedOnASecondMachineThatDiscordRateLimits() {
        val discord = RateLimitedDiscord()

        // Machine A: the landing gate's request.
        testApplication {
            application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = discord.machine()) }
            assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status)
        }
        discord.now += 250

        // Machine B: the gallery's request, a quarter of a second later.
        testApplication {
            application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = discord.machine()) }
            val response = get(token = MEMBER_TOKEN)
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains(TEST_STREAM_HOST))
        }
        assertEquals(1, discord.rateLimited, "the reproduction must actually have hit the limit")
    }

    /**
     * A wait too long to sit on is a 503 carrying Discord's `Retry-After`, and is
     * not cached: once the limit has passed, the same machine answers.
     */
    @Test
    fun aLongRateLimitIsReportedAsUnavailableAndNotRemembered() {
        val discord = RateLimitedDiscord(windowMs = 30_000)

        testApplication {
            application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = discord.machine()) }
            assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status)
        }
        discord.now += 250

        testApplication {
            application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = discord.machine()) }

            val limited = get(token = MEMBER_TOKEN)
            assertEquals(HttpStatusCode.ServiceUnavailable, limited.status)
            assertEquals("30", limited.headers[HttpHeaders.RetryAfter])
            assertFalse(limited.bodyAsText().contains(TEST_STREAM_HOST))

            discord.now += 30_000
            assertEquals(HttpStatusCode.OK, get(token = MEMBER_TOKEN).status)
        }
    }

    /**
     * What the 2026-12-06 logs could not say: which status Discord answered.
     * The status is written down, and the token never is.
     */
    @Test
    fun aDiscordRefusalIsLoggedWithItsStatusAndWithoutTheToken() {
        val discord = RateLimitedDiscord(windowMs = 30_000)
        val logged = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(DiscordFeedPolicyResolver::class.java) as Logger
        logger.addAppender(logged)
        try {
            testApplication {
                application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = discord.machine()) }
                get(token = MEMBER_TOKEN)
            }
            testApplication {
                application { module(testConfig(), httpClient = unusedSoniox(), feedPolicy = discord.machine()) }
                get(token = MEMBER_TOKEN)
            }
        } finally {
            logger.detachAppender(logged)
        }

        val lines = logged.list.map { it.formattedMessage }
        assertTrue(lines.any { "/users/@me/guilds -> 429" in it }, "logged: $lines")
        assertTrue(lines.none { MEMBER_TOKEN in it }, "logged: $lines")
    }

    /**
     * Discord, rate-limiting `/users/@me/guilds` per token: a second ask within
     * [windowMs] of the last one gets a 429 with `Retry-After`, the way Discord
     * answers. [now] is shared by every machine built from it.
     */
    private inner class RateLimitedDiscord(private val windowMs: Long = 1_000) {
        var now = 0L
        var rateLimited = 0
        private val lastGuildsAskMs = mutableMapOf<String?, Long>()

        val client = HttpClient(
            MockEngine { request ->
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                if (!request.url.encodedPath.endsWith("/guilds")) {
                    return@MockEngine respond(ByteReadChannel("""{"id":"$MEMBER_ID"}"""), HttpStatusCode.OK, json)
                }
                val token = request.headers[HttpHeaders.Authorization]
                val last = lastGuildsAskMs[token]
                if (last != null && now - last < windowMs) {
                    rateLimited++
                    val waitMs = windowMs - (now - last)
                    return@MockEngine respond(
                        content = ByteReadChannel(
                            """{"message":"You are being rate limited.","retry_after":${waitMs / 1000.0},"global":false}""",
                        ),
                        status = HttpStatusCode.TooManyRequests,
                        headers = headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            HttpHeaders.RetryAfter to listOf(((waitMs + 999) / 1000).toString()),
                            "X-RateLimit-Scope" to listOf("user"),
                        ),
                    )
                }
                lastGuildsAskMs[token] = now
                respond(ByteReadChannel("""[{"id":"$TEST_GUILD_ID"}]"""), HttpStatusCode.OK, json)
            },
        )

        /** One `:server` machine: its own cache, the shared Discord and clock. */
        fun machine() = DiscordFeedPolicyResolver(
            httpClient = client,
            guildId = TEST_GUILD_ID,
            streamHost = TEST_STREAM_HOST,
            extraVideosUrl = EXTRAS_MANIFEST_URL,
            testUserIds = emptySet(),
            demoVideosUrl = "",
            nowMs = { now },
            sleepMs = { now += it },
        )
    }

    private suspend fun ApplicationTestBuilder.get(token: String) =
        client.get(FEED_POLICY_PATH) {
            header("Fly-Client-IP", "1.1.1.1")
            header(HttpHeaders.Authorization, "Bearer $token")
        }

    private fun resolver(discord: HttpClient, reviewersAllowed: Boolean = false) =
        DiscordFeedPolicyResolver(
            httpClient = discord,
            guildId = TEST_GUILD_ID,
            streamHost = TEST_STREAM_HOST,
            extraVideosUrl = EXTRAS_MANIFEST_URL,
            testUserIds = if (reviewersAllowed) setOf(REVIEWER_ID) else emptySet(),
            demoVideosUrl = if (reviewersAllowed) DEMO_MANIFEST_URL else "",
        )

    /**
     * Stands in for Discord: `/users/@me` answers with an id derived from the
     * bearer token, so one engine plays both accounts, and `/users/@me/guilds`
     * answers with [memberOf].
     */
    private fun discord(
        memberOf: () -> List<String> = { listOf(TEST_GUILD_ID) },
        captured: MutableList<HttpRequestData> = mutableListOf(),
    ) = HttpClient(
        MockEngine { request ->
            captured += request
            val body = if (request.url.encodedPath.endsWith("/guilds")) {
                memberOf().joinToString(prefix = "[", postfix = "]") { """{"id":"$it"}""" }
            } else {
                val reviewer = request.headers[HttpHeaders.Authorization] == "Bearer $REVIEWER_TOKEN"
                """{"id":"${if (reviewer) REVIEWER_ID else MEMBER_ID}"}"""
            }
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )

    /** The feed route must never reach Soniox; calling this fails the test. */
    private fun unusedSoniox() = HttpClient(
        MockEngine { error("the feed route must not call Soniox") },
    )
}
