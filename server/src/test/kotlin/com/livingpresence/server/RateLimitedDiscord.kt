package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel

/**
 * Discord as `:server` meets it with more than one machine up: it rate-limits each
 * route per token, so a second ask about the same token within [windowMs] of the
 * last answered one gets a 429 with `Retry-After`, the way Discord answers.
 *
 * Every machine a test builds from one of these shares it, and so shares [now]:
 * each machine has its own caches, but there is one Discord and one clock, and a
 * machine waiting out a `Retry-After` moves that clock.
 *
 * @param limited The routes it limits. Discord gives each its own bucket; the
 *   2026-12-06 incident was on [GUILDS].
 * @param userIds `/users/@me`'s id for a bearer token; any other token is [OTHER_USER_ID].
 * @param isMember Whether a bearer token's `/users/@me/guilds` includes Apollo.
 */
internal class RateLimitedDiscord(
    private val windowMs: Long = 1_000,
    private val limited: Set<String> = setOf(GUILDS),
    private val userIds: Map<String, String> = emptyMap(),
    private val isMember: (token: String) -> Boolean = { true },
) {
    var now = 0L

    /** Every request it received, answered or not. */
    var asked = 0
        private set
    var rateLimited = 0
        private set
    private val lastAnsweredMs = mutableMapOf<Pair<String, String>, Long>()

    val client = HttpClient(
        MockEngine { request ->
            asked++
            val path = if (request.url.encodedPath.endsWith("/guilds")) GUILDS else ME
            val token = request.headers[HttpHeaders.Authorization].orEmpty().removePrefix("Bearer ")
            val last = lastAnsweredMs[path to token]
            if (path in limited && last != null && now - last < windowMs) {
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
            lastAnsweredMs[path to token] = now
            val body = if (path == GUILDS) {
                if (isMember(token)) """[{"id":"$TEST_GUILD_ID"}]""" else "[]"
            } else {
                """{"id":"${userIds[token] ?: OTHER_USER_ID}"}"""
            }
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        },
    )

    /** One machine's feed policy check: its own cache, this Discord and clock. */
    fun feedMachine(testUserIds: Set<String> = emptySet()) = DiscordFeedPolicyResolver(
        httpClient = client,
        guildId = TEST_GUILD_ID,
        streamHost = TEST_STREAM_HOST,
        extraVideosUrl = EXTRAS_MANIFEST_URL,
        testUserIds = testUserIds,
        demoVideosUrl = if (testUserIds.isEmpty()) "" else DEMO_MANIFEST_URL,
        nowMs = { now },
        sleepMs = { now += it },
    )

    /** One machine's caption key check: its own cache, this Discord and clock. */
    fun captionMachine(testUserIds: Set<String> = emptySet()) = DiscordGuildAuthorizer(
        httpClient = client,
        guildId = TEST_GUILD_ID,
        testUserIds = testUserIds,
        nowMs = { now },
        sleepMs = { now += it },
    )

    companion object {
        const val ME = "/users/@me"
        const val GUILDS = "/users/@me/guilds"
        const val OTHER_USER_ID = "300000000000000003"
    }
}
