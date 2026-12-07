package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Mints only for members of the Apollo Discord guild.
 *
 * The caller presents the same Discord access token the app already obtained to
 * get through the landing-screen gate; this asks Discord which guilds that token
 * can see and looks for [guildId]. It is the server-side restatement of the
 * client's `isApolloMember`, and it has to be server-side: the client's own check
 * decides what the *UI* shows, which is not a constraint on anyone calling this
 * endpoint directly.
 *
 * **Fails closed.** A token Discord rejects and a token that sees no Apollo are
 * refused, and a Discord outage mints nothing either. Failing open on the outage
 * would be more forgiving to users and would also mean anyone could mint keys
 * during it, which defeats the point of having the check at all.
 *
 * **A question Discord did not answer is not a refusal, and is not cached.** It
 * comes back as [AuthorizationDecision.Unavailable], which the route answers with
 * a 503 the caption loop retries. This service runs on more than one machine, and
 * each caches only what it asked. At a launch the feed policy and the first
 * caption key ask Discord about the same token within a second, and when they
 * land on different machines the second ask can be rate-limited. As a refusal,
 * that 429 would stop a member's captions and be cached for five minutes. How
 * Discord is asked, and how long a rate limit is waited out inside one request,
 * is [DiscordApi]'s, shared with [DiscordFeedPolicyResolver].
 *
 * **Matches on the snowflake only.** Guild *names* are not unique on Discord, so
 * the client's name-based fallback (convenient before an id is configured) is
 * deliberately not reproduced here — anyone could stand up their own "Apollo".
 * [ServerConfig] refuses to boot without an id for the same reason.
 *
 * **Answers are cached per token** for [CACHE_TTL_MS]. Captions reconnect through
 * a long video and each reconnect mints a fresh key, so an uncached check would
 * turn one viewer into a stream of Discord calls and reach Discord's rate limit.
 * The cache is keyed on [tokenCacheKey], never the token itself.
 */
class DiscordGuildAuthorizer(
    httpClient: HttpClient,
    private val guildId: String,
    /**
     * Review accounts, which caption without being Apollo members.
     *
     * The same snowflakes `DiscordFeedPolicyResolver` confines to the demo feed:
     * an account handed to app-store review has to be able to *use* the feature,
     * or the reviewer's only experience of captions is an error. It is checked
     * only after the guild check has already failed, so the common path is
     * unchanged.
     *
     * This does put the Soniox bill behind an account given to strangers. What
     * bounds it is what bounds every other caller — the per-client rate limit and
     * the one-hour session cap — not this list being short.
     */
    private val testUserIds: Set<String> = emptySet(),
    json: Json = Json { ignoreUnknownKeys = true },
    private val nowMs: () -> Long = System::currentTimeMillis,
    apiBase: String = DISCORD_API_BASE,
    /** Waits out a short `Retry-After`. Tests replace it so they do not sleep. */
    sleepMs: suspend (Long) -> Unit = { delay(it) },
) : Authorizer {

    private val discord = DiscordApi(
        httpClient = httpClient,
        apiBase = apiBase,
        json = json,
        sleepMs = sleepMs,
        log = LoggerFactory.getLogger(DiscordGuildAuthorizer::class.java),
    )
    private val cache = mutableMapOf<String, CachedDecision>()
    private val cacheLock = Mutex()

    override suspend fun authorize(call: ApplicationCall): AuthorizationDecision {
        val token = call.request.header(HttpHeaders.Authorization)
            ?.removePrefix("Bearer ")
            ?.trim()
            .orEmpty()
        if (token.isEmpty()) return AuthorizationDecision.Denied(NOT_SIGNED_IN)

        val key = tokenCacheKey(token)
        cached(key)?.let { return it }

        val decision = decide(token)
        // Answers only. Caching an unanswered question would refuse this token on
        // this machine for the whole TTL, long after Discord would have answered.
        if (decision !is AuthorizationDecision.Unavailable) remember(key, decision)
        return decision
    }

    private suspend fun decide(token: String): AuthorizationDecision =
        when (val guilds = discord.read("/users/@me/guilds", token, ListSerializer(Guild.serializer()))) {
            is DiscordRead.Answer -> when {
                guilds.value.any { it.id == guildId } -> AuthorizationDecision.Allowed
                // Not a member. The review accounts still caption — see
                // [testUserIds] — and asking who this is only now keeps a
                // member's mint at one Discord call, which is the case that
                // happens on every caption reconnect.
                testUserIds.isNotEmpty() -> asReviewAccount(token)
                else -> AuthorizationDecision.Denied(NOT_A_MEMBER)
            }
            DiscordRead.TokenRejected -> AuthorizationDecision.Denied(TOKEN_REJECTED)
            is DiscordRead.NoAnswer -> unavailable(guilds.retryAfterSeconds)
        }

    /**
     * Allowed if the token's owner is a configured review account, and refused as
     * [NOT_A_MEMBER] if Discord says it is someone else.
     *
     * Reads `/users/@me` itself rather than borrowing [DiscordFeedPolicyResolver]'s
     * answer to it. The two checks answer different questions — who may spend the
     * Soniox account, and where an account's videos are — and are deliberately
     * independent, so that a deployment can answer them differently and neither
     * starts failing because of the other's configuration. They share only
     * [DiscordApi], the way of asking.
     *
     * An unanswered read is [AuthorizationDecision.Unavailable], not a refusal:
     * the review account is the one an app-store reviewer is using, and it must
     * not lose captions to a rate limit any more than a member may.
     */
    private suspend fun asReviewAccount(token: String): AuthorizationDecision =
        when (val user = discord.read("/users/@me", token, User.serializer())) {
            is DiscordRead.Answer -> when (user.value.id) {
                "" -> unavailable(retryAfterSeconds = null)
                in testUserIds -> AuthorizationDecision.Allowed
                else -> AuthorizationDecision.Denied(NOT_A_MEMBER)
            }
            DiscordRead.TokenRejected -> AuthorizationDecision.Denied(TOKEN_REJECTED)
            is DiscordRead.NoAnswer -> unavailable(user.retryAfterSeconds)
        }

    private fun unavailable(retryAfterSeconds: Long?) =
        AuthorizationDecision.Unavailable(DISCORD_UNREACHABLE, retryAfterSeconds)

    private suspend fun cached(key: String): AuthorizationDecision? = cacheLock.withLock {
        val hit = cache[key] ?: return@withLock null
        if (hit.expiresAtMs <= nowMs()) {
            cache.remove(key)
            null
        } else {
            hit.decision
        }
    }

    private suspend fun remember(key: String, decision: AuthorizationDecision) = cacheLock.withLock {
        // Refusals are cached too, and for the same duration: a client that keeps
        // retrying a token Discord already refused must not become a way to spend
        // this service's Discord rate limit.
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        cache[key] = CachedDecision(decision, nowMs() + CACHE_TTL_MS)
    }

    private data class CachedDecision(val decision: AuthorizationDecision, val expiresAtMs: Long)

    @Serializable
    private data class Guild(val id: String)

    @Serializable
    private data class User(val id: String)

    companion object {
        const val DISCORD_API_BASE = "https://discord.com/api/v10"

        /**
         * Five minutes. Long enough that a video's reconnects cost one Discord call,
         * short enough that someone removed from Apollo loses captions promptly —
         * the app re-checks membership at every launch, so this is the only window
         * in which the two can disagree.
         */
        const val CACHE_TTL_MS = 5 * 60 * 1000L

        /** Bounded so a flood of distinct tokens cannot grow this without limit. */
        const val MAX_CACHE_ENTRIES = 10_000

        const val NOT_SIGNED_IN = "Connect to Discord to use captions."
        const val NOT_A_MEMBER = "Captions are for members of the Apollo server."
        const val TOKEN_REJECTED = "Your Discord sign-in has expired. Reconnect to use captions."
        const val DISCORD_UNREACHABLE = "Could not verify your Discord membership right now."
    }
}
