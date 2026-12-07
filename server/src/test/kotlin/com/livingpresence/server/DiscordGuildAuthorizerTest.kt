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
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.slf4j.LoggerFactory

/**
 * The identity gate.
 *
 * These run through the real route rather than calling `authorize` directly, so
 * they also pin the thing that actually matters operationally: a caller who is not
 * an Apollo member never reaches [SonioxTokenService], and therefore never costs a
 * Soniox call.
 */
private const val REVIEWER_ID = "100000000000000001"
private const val REVIEWER_TOKEN = "reviewer-token"
private const val MEMBER_TOKEN = "member-token"

class DiscordGuildAuthorizerTest {

    @Test
    fun anApolloMemberIsMinted() = testApplication {
        val discord = discordReturning(guilds = """[{"id":"$TEST_GUILD_ID"}]""")
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        val response = post(token = "member-token")

        assertEquals(HttpStatusCode.Created, response)
    }

    @Test
    fun someoneOnOtherServersIsRefused() = testApplication {
        val discord = discordReturning(guilds = """[{"id":"111"},{"id":"222"}]""")
        var minted = 0
        application {
            module(testConfig(), httpClient = soniox { minted++ }, authorizer = authorizer(discord))
        }

        val response = post(token = "outsider-token")

        assertEquals(HttpStatusCode.Forbidden, response)
        assertEquals(0, minted, "a non-member must not cost a Soniox call")
    }

    @Test
    fun aRequestWithNoTokenIsRefusedWithoutCallingDiscord() = testApplication {
        val calls = mutableListOf<HttpRequestData>()
        val discord = discordReturning(guilds = "[]", captured = calls)
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        val response = client.post(TEMPORARY_KEY_PATH) { header("Fly-Client-IP", "1.1.1.1") }.status

        assertEquals(HttpStatusCode.Forbidden, response)
        assertTrue(calls.isEmpty(), "no token is answerable here; Discord should not be asked")
    }

    @Test
    fun anExpiredTokenIsRefused() = testApplication {
        val discord = discordReturning(guilds = "", status = HttpStatusCode.Unauthorized)
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.Forbidden, post(token = "stale-token"))
    }

    /**
     * Failing closed is the deliberate choice: an outage that let anyone mint would
     * be a window in which the gate does not exist, which is worse than captions
     * being unavailable for its duration. But it is a 503, not a 403: the app's
     * caption loop retries a 503 and stops for good on a 403.
     */
    @Test
    fun aDiscordOutageMintsNothingAndIsNotReportedAsARefusal() = testApplication {
        val discord = HttpClient(MockEngine { throw RuntimeException("connection reset") })
        var minted = 0
        application { module(testConfig(), httpClient = soniox { minted++ }, authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.ServiceUnavailable, post(token = "any-token"))
        assertEquals(0, minted)
    }

    @Test
    fun aDiscordServerErrorMintsNothingAndIsNotReportedAsARefusal() = testApplication {
        var minted = 0
        val discord = discordReturning(guilds = "", status = HttpStatusCode.BadGateway)
        application { module(testConfig(), httpClient = soniox { minted++ }, authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.ServiceUnavailable, post(token = MEMBER_TOKEN))
        assertEquals(0, minted)
    }

    @Test
    fun anAnswerThatDoesNotParseIsNotARefusal() = testApplication {
        val discord = discordReturning(guilds = "<html>upstream error</html>")
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.ServiceUnavailable, post(token = MEMBER_TOKEN))
    }

    /** An outage is not remembered: the first ask after Discord recovers is answered. */
    @Test
    fun anOutageIsNotCached() = testApplication {
        var discordUp = false
        val discord = HttpClient(
            MockEngine {
                if (!discordUp) throw RuntimeException("connection reset")
                respond(
                    content = ByteReadChannel("""[{"id":"$TEST_GUILD_ID"}]"""),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.ServiceUnavailable, post(token = MEMBER_TOKEN))
        discordUp = true
        assertEquals(HttpStatusCode.Created, post(token = MEMBER_TOKEN))
    }

    /**
     * Answers stay cached, refusals included: a client retrying a token Discord
     * already refused must not become a way to spend this service's Discord limit.
     */
    @Test
    fun aRejectedTokenAndANonMemberAreEachAskedAboutOnce() = testApplication {
        val calls = mutableListOf<HttpRequestData>()
        val discord = HttpClient(
            MockEngine { request ->
                calls += request
                val stale = request.headers[HttpHeaders.Authorization] == "Bearer stale-token"
                respond(
                    content = ByteReadChannel(if (stale) "" else "[]"),
                    status = if (stale) HttpStatusCode.Unauthorized else HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        repeat(3) {
            assertEquals(HttpStatusCode.Forbidden, post(token = "stale-token"))
            assertEquals(HttpStatusCode.Forbidden, post(token = "outsider-token"))
        }
        assertEquals(2, calls.size)
    }

    /**
     * The caption half of the 2026-12-06 incident. At a launch the app asks for its
     * feed policy and then, once a video plays, for a caption key. With two Fly
     * machines up those can land on different machines, so the second machine asks
     * Discord about the same token a moment after the first did, and Discord
     * rate-limits it. As a refusal, that 429 stopped the member's captions and was
     * cached for five minutes.
     */
    @Test
    fun aMemberIsMintedForOnASecondMachineThatDiscordRateLimits() {
        val discord = RateLimitedDiscord()
        var minted = 0

        // Machine A: the launch's feed policy request.
        testApplication {
            application {
                module(
                    testConfig(),
                    httpClient = soniox { minted++ },
                    authorizer = discord.captionMachine(),
                    feedPolicy = discord.feedMachine(),
                )
            }
            assertEquals(HttpStatusCode.OK, feedPolicy(token = MEMBER_TOKEN).status)
        }
        discord.now += 250

        // Machine B: the first caption key, a quarter of a second later.
        testApplication {
            application {
                module(
                    testConfig(),
                    httpClient = soniox { minted++ },
                    authorizer = discord.captionMachine(),
                    feedPolicy = discord.feedMachine(),
                )
            }
            assertEquals(HttpStatusCode.Created, post(token = MEMBER_TOKEN))
        }
        assertEquals(1, discord.rateLimited, "the reproduction must actually have hit the limit")
        assertEquals(1, minted)
    }

    /**
     * A wait too long to sit on is a 503 carrying Discord's `Retry-After`, and is
     * not cached: once the limit has passed, the same machine mints.
     */
    @Test
    fun aLongRateLimitIsReportedAsUnavailableAndNotRemembered() {
        val discord = RateLimitedDiscord(windowMs = 30_000)
        var minted = 0

        testApplication {
            application { module(testConfig(), httpClient = soniox(), authorizer = discord.captionMachine()) }
            assertEquals(HttpStatusCode.Created, post(token = MEMBER_TOKEN))
        }
        discord.now += 250

        testApplication {
            application {
                module(testConfig(), httpClient = soniox { minted++ }, authorizer = discord.captionMachine())
            }

            val limited = mint(token = MEMBER_TOKEN)
            assertEquals(HttpStatusCode.ServiceUnavailable, limited.status)
            assertEquals("30", limited.headers[HttpHeaders.RetryAfter])
            assertEquals(0, minted)

            discord.now += 30_000
            assertEquals(HttpStatusCode.Created, post(token = MEMBER_TOKEN))
            assertEquals(1, minted)
        }
    }

    /**
     * The review account is the one an app-store reviewer is using. It reaches the
     * identity read only after the guild check, and that read can be rate-limited
     * too: the feed policy asked `/users/@me` for the same token a moment earlier.
     * It used to read as "not a review account", a cached 403.
     */
    @Test
    fun aReviewAccountWhoseIdentityReadIsRateLimitedIsNotRefused() {
        val discord = RateLimitedDiscord(
            windowMs = 30_000,
            limited = setOf(RateLimitedDiscord.ME),
            userIds = mapOf(REVIEWER_TOKEN to REVIEWER_ID),
            isMember = { false },
        )

        testApplication {
            application {
                module(
                    testConfig(),
                    httpClient = soniox(),
                    authorizer = discord.captionMachine(setOf(REVIEWER_ID)),
                    feedPolicy = discord.feedMachine(setOf(REVIEWER_ID)),
                )
            }
            assertEquals(HttpStatusCode.OK, feedPolicy(token = REVIEWER_TOKEN).status)
        }
        discord.now += 250

        testApplication {
            application {
                module(testConfig(), httpClient = soniox(), authorizer = discord.captionMachine(setOf(REVIEWER_ID)))
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, post(token = REVIEWER_TOKEN))

            discord.now += 30_000
            assertEquals(HttpStatusCode.Created, post(token = REVIEWER_TOKEN))
        }
    }

    /**
     * What the 2026-12-06 logs could not say: which status Discord answered.
     * The status is written down under this class's name, and the token never is.
     */
    @Test
    fun aDiscordRefusalIsLoggedWithItsStatusAndWithoutTheToken() {
        val discord = RateLimitedDiscord(windowMs = 30_000)
        val logged = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(DiscordGuildAuthorizer::class.java) as Logger
        logger.addAppender(logged)
        try {
            repeat(2) {
                testApplication {
                    application { module(testConfig(), httpClient = soniox(), authorizer = discord.captionMachine()) }
                    post(token = MEMBER_TOKEN)
                }
            }
        } finally {
            logger.detachAppender(logged)
        }

        val lines = logged.list.map { it.formattedMessage }
        assertTrue(lines.any { "/users/@me/guilds -> 429" in it }, "logged: $lines")
        assertTrue(lines.none { MEMBER_TOKEN in it }, "logged: $lines")
    }

    @Test
    fun repeatedRequestsCostOneDiscordCall() = testApplication {
        // Captions reconnect through a long video and mint a key each time. Without
        // the cache one viewer becomes a stream of Discord calls and hits its limit.
        val calls = mutableListOf<HttpRequestData>()
        val discord = discordReturning(guilds = """[{"id":"$TEST_GUILD_ID"}]""", captured = calls)
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        repeat(4) { assertEquals(HttpStatusCode.Created, post(token = "member-token")) }

        assertEquals(1, calls.size)
    }

    @Test
    fun theCacheDoesNotConfuseOneUserForAnother() = testApplication {
        val discord = HttpClient(
            MockEngine { request ->
                val member = request.headers[HttpHeaders.Authorization] == "Bearer member-token"
                respond(
                    content = ByteReadChannel(if (member) """[{"id":"$TEST_GUILD_ID"}]""" else """[]"""),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.Created, post(token = "member-token"))
        assertEquals(HttpStatusCode.Forbidden, post(token = "outsider-token"))
        assertEquals(HttpStatusCode.Created, post(token = "member-token"))
    }

    @Test
    fun collidingStringHashesCannotReuseAnotherTokensAllowedDecision() = testApplication {
        val memberToken = "member-Aa"
        val outsiderToken = "member-BB"
        assertEquals(memberToken.hashCode(), outsiderToken.hashCode(), "regression input must collide")
        var calls = 0
        val discord = HttpClient(MockEngine { request ->
            calls++
            val member = request.headers[HttpHeaders.Authorization] == "Bearer $memberToken"
            respond(
                content = ByteReadChannel(if (member) """[{"id":"$TEST_GUILD_ID"}]""" else "[]"),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        application { module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord)) }

        assertEquals(HttpStatusCode.Created, post(token = memberToken))
        assertEquals(HttpStatusCode.Forbidden, post(token = outsiderToken))
        assertEquals(HttpStatusCode.Created, post(token = memberToken))
        assertEquals(HttpStatusCode.Forbidden, post(token = outsiderToken))
        assertEquals(2, calls, "both decisions should be cached independently")
    }

    @Test
    fun aRevokedMembershipIsRecheckedOnceTheCacheExpires() = testApplication {
        var member = true
        val discord = HttpClient(
            MockEngine {
                respond(
                    content = ByteReadChannel(if (member) """[{"id":"$TEST_GUILD_ID"}]""" else """[]"""),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        var now = 0L
        application {
            module(
                testConfig(),
                httpClient = soniox(),
                authorizer = DiscordGuildAuthorizer(discord, TEST_GUILD_ID, nowMs = { now }),
            )
        }

        assertEquals(HttpStatusCode.Created, post(token = "member-token"))
        member = false
        assertEquals(HttpStatusCode.Created, post(token = "member-token"), "still cached")

        now += DiscordGuildAuthorizer.CACHE_TTL_MS + 1
        assertEquals(HttpStatusCode.Forbidden, post(token = "member-token"))
    }

    /**
     * A review account is not on Apollo, so the guild check turns it away — and it
     * still has to caption, or the reviewer's only experience of the feature is an
     * error.
     */
    @Test
    fun aReviewAccountIsMintedForWithoutBeingAnApolloMember() = testApplication {
        val discord = discordFor(memberOf = emptyList())
        application {
            module(
                testConfig(),
                httpClient = soniox(),
                authorizer = DiscordGuildAuthorizer(discord, TEST_GUILD_ID, testUserIds = setOf(REVIEWER_ID)),
            )
        }

        assertEquals(HttpStatusCode.Created, post(token = REVIEWER_TOKEN))
    }

    @Test
    fun anAccountThatIsNeitherAMemberNorAReviewerIsStillRefused() = testApplication {
        val discord = discordFor(memberOf = emptyList())
        var minted = 0
        application {
            module(
                testConfig(),
                httpClient = soniox { minted++ },
                authorizer = DiscordGuildAuthorizer(discord, TEST_GUILD_ID, testUserIds = setOf(REVIEWER_ID)),
            )
        }

        assertEquals(HttpStatusCode.Forbidden, post(token = "outsider-token"))
        assertEquals(0, minted, "a non-member must not cost a Soniox call")
    }

    /**
     * The identity read happens only after the guild check fails, so the path taken
     * on every caption reconnect still costs one Discord call.
     */
    @Test
    fun aMemberIsNotAskedWhoTheyAre() = testApplication {
        val calls = mutableListOf<HttpRequestData>()
        val discord = discordFor(memberOf = listOf(TEST_GUILD_ID), captured = calls)
        application {
            module(
                testConfig(),
                httpClient = soniox(),
                authorizer = DiscordGuildAuthorizer(discord, TEST_GUILD_ID, testUserIds = setOf(REVIEWER_ID)),
            )
        }

        assertEquals(HttpStatusCode.Created, post(token = MEMBER_TOKEN))

        assertTrue(calls.none { it.url.encodedPath.endsWith("/@me") })
        assertEquals(1, calls.size)
    }

    /** With no review accounts configured, `/users/@me` is never requested at all. */
    @Test
    fun anEmptyAllowlistNeverReachesForAnIdentity() = testApplication {
        val calls = mutableListOf<HttpRequestData>()
        val discord = discordFor(memberOf = emptyList(), captured = calls)
        application {
            module(testConfig(), httpClient = soniox(), authorizer = authorizer(discord))
        }

        assertEquals(HttpStatusCode.Forbidden, post(token = "outsider-token"))
        assertTrue(calls.none { it.url.encodedPath.endsWith("/@me") })
    }

    /**
     * Answers `/users/@me/guilds` with [memberOf] and `/users/@me` with an id
     * derived from the bearer token, so one engine plays both accounts.
     */
    private fun discordFor(
        memberOf: List<String>,
        captured: MutableList<HttpRequestData> = mutableListOf(),
    ) = HttpClient(
        MockEngine { request ->
            captured += request
            val body = if (request.url.encodedPath.endsWith("/guilds")) {
                memberOf.joinToString(prefix = "[", postfix = "]") { """{"id":"$it"}""" }
            } else {
                val reviewer = request.headers[HttpHeaders.Authorization] == "Bearer $REVIEWER_TOKEN"
                """{"id":"${if (reviewer) REVIEWER_ID else "300000000000000003"}"}"""
            }
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )

    private suspend fun ApplicationTestBuilder.post(token: String) = mint(token).status

    private suspend fun ApplicationTestBuilder.mint(token: String) =
        client.post(TEMPORARY_KEY_PATH) {
            header("Fly-Client-IP", "1.1.1.1")
            header(HttpHeaders.Authorization, "Bearer $token")
        }

    private suspend fun ApplicationTestBuilder.feedPolicy(token: String) =
        client.get(FEED_POLICY_PATH) {
            header("Fly-Client-IP", "1.1.1.1")
            header(HttpHeaders.Authorization, "Bearer $token")
        }

    private fun authorizer(discord: HttpClient) = DiscordGuildAuthorizer(discord, TEST_GUILD_ID)

    private fun discordReturning(
        guilds: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        captured: MutableList<HttpRequestData> = mutableListOf(),
    ) = HttpClient(
        MockEngine { request ->
            captured += request
            respond(
                content = ByteReadChannel(guilds),
                status = status,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )

    private fun soniox(onCall: () -> Unit = {}) = HttpClient(
        MockEngine {
            onCall()
            respond(
                content = ByteReadChannel("""{"api_key":"temp-key-123","expires_at":"2026-08-31T12:00:00Z"}"""),
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )
}
