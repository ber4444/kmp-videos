package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * The caller's feed, in full.
 *
 * Not a description of what to filter — the app has nothing to filter *from*.
 * These two values are the only sources it has, so an account is confined to a
 * feed by being handed less of them, not by being told to hide something it
 * already holds.
 */
@Serializable
data class FeedPolicy(
    /**
     * Scheme and authority every numbered-event URL is built from. Empty means the
     * caller gets no numbered events at all — not hidden, unreachable.
     */
    @SerialName("stream_host") val streamHost: String = "",
    /**
     * Raw URL of the caller's manifest: the members' extras list, or a review
     * account's demo list. Empty means no manifest is fetched.
     */
    @SerialName("manifest_url") val manifestUrl: String = "",
)

/** Whether a caller gets a feed, and which one. */
sealed interface FeedDecision {
    data class Granted(val policy: FeedPolicy) : FeedDecision

    /** [reason] is user-facing text, as in [AuthorizationDecision.Denied]. */
    data class Denied(val reason: String) : FeedDecision

    /**
     * No decision this time, because Discord did not answer the question: it
     * rate-limited it, failed, or could not be reached.
     *
     * Not a [Denied]. A refusal is an answer about the caller, and the app acts on
     * it: the landing gate drops a stored session over one, and the gallery reads
     * one as "nothing to watch". A rate limit says nothing about the caller.
     * Reporting every unanswered question as a refusal is how a member was shown
     * an empty feed on 2026-12-06. It grants nothing either, so the service still
     * fails closed. It only tells the caller which of the two happened.
     *
     * @property retryAfterSeconds When Discord said it may be asked again, if it said.
     */
    data class Unavailable(val reason: String, val retryAfterSeconds: Long? = null) : FeedDecision
}

/**
 * Decides what a caller may watch.
 *
 * Separate from [Authorizer] because the questions differ: that one asks whether
 * a caller may spend the Soniox account, this one asks which videos they see. A
 * deployment could reasonably answer them differently, and the caption route must
 * not start depending on feed configuration to keep working.
 */
fun interface FeedPolicyResolver {

    suspend fun resolve(call: ApplicationCall): FeedDecision
}

/**
 * The shipped [FeedPolicyResolver]: Apollo members get the stream host and the
 * extras manifest, the configured review accounts get the demo manifest alone,
 * and everyone else is refused.
 *
 * **This is the Apollo membership check.** It used to be a client-side one, with
 * the stream host and the extras URL compiled into every build; membership then
 * decided what the UI *showed* while the addresses themselves shipped to anyone
 * who could unzip an APK. Here the addresses are the answer: an account that is
 * not a member is not told where the streams are, so there is nothing for a
 * patched client to reveal. The apps hold no host, no manifest URL and no account
 * list of their own.
 *
 * **Matches on the snowflake only.** Discord usernames can be changed and a
 * released one can be re-registered, so a username in the allowlist would be an
 * exemption inherited by whoever claims it next. Ids are permanent, which is the
 * only property that makes an allowlist meaningful.
 *
 * **Identity is checked before membership.** A review account gets no stream host
 * even if it is on Apollo — the guild call is skipped for it entirely — so one
 * that is later added to the server keeps the demo feed rather than silently
 * gaining the real catalogue.
 *
 * **Fails closed**, and caches answers per token for [CACHE_TTL_MS], for the
 * reasons given on [DiscordGuildAuthorizer]: the gallery reloads on every launch
 * and pull to refresh, so an uncached check would be a Discord call per refresh.
 *
 * **A question Discord did not answer is not a refusal, and is not cached.** This
 * service runs on more than one machine, and each caches only what it asked. The
 * app refreshes its Discord token on every launch, so a launch's requests are
 * cache misses wherever they land. Two of them a moment apart on two machines put
 * the same question to Discord twice, and Discord limits `/users/@me/guilds` per
 * user (seen at one request per ~1.1 s; Discord publishes no number and changes
 * it, so the headers are what count). A short `Retry-After` is waited out and the
 * question asked once more. A longer one, a Discord failure and a network error
 * become [FeedDecision.Unavailable], which grants nothing but lets the next
 * request ask again. Only Discord rejecting the token itself (401) is a refusal.
 */
class DiscordFeedPolicyResolver(
    private val httpClient: HttpClient,
    private val guildId: String,
    private val streamHost: String,
    private val extraVideosUrl: String,
    private val testUserIds: Set<String>,
    private val demoVideosUrl: String,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val apiBase: String = DiscordGuildAuthorizer.DISCORD_API_BASE,
    /** Waits out a short `Retry-After`. Tests replace it so they do not sleep. */
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) : FeedPolicyResolver {

    private val log = LoggerFactory.getLogger(DiscordFeedPolicyResolver::class.java)
    private val cache = mutableMapOf<Int, CachedDecision>()
    private val cacheLock = Mutex()

    override suspend fun resolve(call: ApplicationCall): FeedDecision {
        val token = call.request.header(HttpHeaders.Authorization)
            ?.removePrefix("Bearer ")
            ?.trim()
            .orEmpty()
        if (token.isEmpty()) return FeedDecision.Denied(NOT_SIGNED_IN)

        val key = token.hashCode()
        cached(key)?.let { return it }

        val decision = decide(token)
        // Answers only. Caching an unanswered question would refuse this token on
        // this machine for the whole TTL, long after Discord would have answered.
        if (decision !is FeedDecision.Unavailable) remember(key, decision)
        return decision
    }

    private suspend fun decide(token: String): FeedDecision {
        val userId = when (val user = read("/users/@me", token, User.serializer())) {
            is DiscordRead.Answer -> user.value.id.ifEmpty { return unavailable(retryAfterSeconds = null) }
            DiscordRead.TokenRejected -> return FeedDecision.Denied(TOKEN_REJECTED)
            is DiscordRead.NoAnswer -> return unavailable(user.retryAfterSeconds)
        }
        if (userId in testUserIds) {
            // No stream host, deliberately: a review account is meant to see the
            // demo list and nothing else, and withholding the host is what makes
            // that true of the streams rather than only of the gallery.
            //
            // A named review account with no manifest behind it is a
            // misconfiguration whose safe reading is "no feed" — falling through
            // to the membership check would hand the real catalogue to an account
            // singled out precisely to be kept away from it.
            return if (demoVideosUrl.isNotEmpty()) {
                FeedDecision.Granted(FeedPolicy(streamHost = "", manifestUrl = demoVideosUrl))
            } else {
                FeedDecision.Denied(NO_DEMO_FEED)
            }
        }
        return when (val guilds = read("/users/@me/guilds", token, ListSerializer(Guild.serializer()))) {
            is DiscordRead.Answer -> if (guilds.value.any { it.id == guildId }) {
                FeedDecision.Granted(FeedPolicy(streamHost = streamHost, manifestUrl = extraVideosUrl))
            } else {
                FeedDecision.Denied(NOT_A_MEMBER)
            }
            DiscordRead.TokenRejected -> FeedDecision.Denied(TOKEN_REJECTED)
            is DiscordRead.NoAnswer -> unavailable(guilds.retryAfterSeconds)
        }
    }

    private fun unavailable(retryAfterSeconds: Long?) =
        FeedDecision.Unavailable(DISCORD_UNREACHABLE, retryAfterSeconds)

    /**
     * Asks Discord for [path] with the caller's [token], waiting out and retrying
     * one short rate limit.
     *
     * Every non-success is logged with its status and Discord's rate-limit
     * headers, and never with the token: the path is the only part of the request
     * that is written down.
     */
    private suspend fun <T> read(path: String, token: String, serializer: KSerializer<T>): DiscordRead<T> {
        var retried = false
        while (true) {
            val response = try {
                httpClient.get("$apiBase$path") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("Discord GET {} failed: {}", path, e::class.simpleName)
                return DiscordRead.NoAnswer(retryAfterSeconds = null)
            }

            val status = response.status
            if (status.isSuccess()) {
                val value = runCatching { json.decodeFromString(serializer, response.bodyAsText()) }
                    .getOrElse {
                        log.warn("Discord GET {} -> {} with a body that does not parse", path, status.value)
                        return DiscordRead.NoAnswer(retryAfterSeconds = null)
                    }
                return DiscordRead.Answer(value)
            }

            val retryAfterMs = if (status == HttpStatusCode.TooManyRequests) {
                retryAfterMs(response).also {
                    log.warn(
                        "Discord GET {} -> 429, retry after {} ms (scope {}, global {}, bucket {})",
                        path,
                        it,
                        response.headers["X-RateLimit-Scope"],
                        response.headers["X-RateLimit-Global"],
                        response.headers["X-RateLimit-Bucket"],
                    )
                }
            } else {
                log.warn("Discord GET {} -> {}", path, status.value)
                null
            }
            when {
                // The token itself is refused: an answer about this caller, so a
                // refusal. Any other status says nothing about who is asking.
                status == HttpStatusCode.Unauthorized -> return DiscordRead.TokenRejected
                !retried && retryAfterMs != null && retryAfterMs <= MAX_RETRY_WAIT_MS -> {
                    retried = true
                    sleepMs(retryAfterMs)
                }
                else -> return DiscordRead.NoAnswer(retryAfterMs?.let { (it + 999) / 1000 })
            }
        }
    }

    /**
     * How long Discord asked to wait: the body's `retry_after`, which has a
     * fraction, or else the whole seconds of `Retry-After`. Null when it said
     * neither, which is never waited on.
     */
    private suspend fun retryAfterMs(response: HttpResponse): Long? {
        val seconds = runCatching { json.decodeFromString<RateLimited>(response.bodyAsText()).retryAfter }.getOrNull()
            ?: response.headers[HttpHeaders.RetryAfter]?.trim()?.toDoubleOrNull()
        return seconds?.takeIf { it >= 0 }?.let { (it * 1000).toLong() }
    }

    private suspend fun cached(key: Int): FeedDecision? = cacheLock.withLock {
        val hit = cache[key] ?: return@withLock null
        if (hit.expiresAtMs <= nowMs()) {
            cache.remove(key)
            null
        } else {
            hit.decision
        }
    }

    private suspend fun remember(key: Int, decision: FeedDecision) = cacheLock.withLock {
        if (cache.size >= DiscordGuildAuthorizer.MAX_CACHE_ENTRIES) cache.clear()
        cache[key] = CachedDecision(decision, nowMs() + CACHE_TTL_MS)
    }

    private data class CachedDecision(val decision: FeedDecision, val expiresAtMs: Long)

    @Serializable
    private data class User(val id: String)

    @Serializable
    private data class Guild(val id: String)

    /** The body of a Discord 429. */
    @Serializable
    private data class RateLimited(@SerialName("retry_after") val retryAfter: Double)

    /** What asking Discord came to. */
    private sealed interface DiscordRead<out T> {
        data class Answer<T>(val value: T) : DiscordRead<T>

        /** Discord refused the token (401). */
        data object TokenRejected : DiscordRead<Nothing>

        /** Rate-limited, failing or unreachable: nothing is known about the caller. */
        data class NoAnswer(val retryAfterSeconds: Long?) : DiscordRead<Nothing>
    }

    companion object {
        /** Five minutes, matching [DiscordGuildAuthorizer.CACHE_TTL_MS]. */
        const val CACHE_TTL_MS = DiscordGuildAuthorizer.CACHE_TTL_MS

        /**
         * The longest `Retry-After` waited out inside one request. A launch's two
         * requests on two machines are under a second apart, so the wait they
         * cause is about that long; anything much longer is better answered with
         * a 503 than with a request the app sits on.
         */
        const val MAX_RETRY_WAIT_MS = 2_000L

        const val NOT_SIGNED_IN = "Connect to Discord to load the feed."
        const val NOT_A_MEMBER = "User must be on the Apollo server."
        const val NO_DEMO_FEED = "No demo feed is configured for this account."
        const val TOKEN_REJECTED = "Your Discord sign-in has expired. Reconnect to load the feed."
        const val DISCORD_UNREACHABLE = "Could not verify your Discord account right now."
    }
}
