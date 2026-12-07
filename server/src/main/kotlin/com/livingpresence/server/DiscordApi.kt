package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.Logger

/**
 * What asking Discord about a caller's token came to.
 *
 * Three outcomes rather than two, because "Discord said no" and "Discord did not
 * say" are different facts, and each route that asks has to keep them apart: one
 * is a refusal the app acts on, the other is a request to ask again.
 */
internal sealed interface DiscordRead<out T> {
    data class Answer<T>(val value: T) : DiscordRead<T>

    /** Discord refused the token (401). An answer about the caller. */
    data object TokenRejected : DiscordRead<Nothing>

    /**
     * Rate-limited, failing, unreachable, or answering with a body that does not
     * parse: nothing is known about the caller.
     *
     * @property retryAfterSeconds When Discord said it may be asked again, if it said.
     */
    data class NoAnswer(val retryAfterSeconds: Long?) : DiscordRead<Nothing>
}

/**
 * Asks Discord about a caller with the caller's own token, for both membership
 * checks: [DiscordGuildAuthorizer] (caption keys) and [DiscordFeedPolicyResolver]
 * (the feed).
 *
 * The two still decide independently, each from its own reads; what they share is
 * only how a read is made and what its outcome means. That part has to be the same
 * for both, because both are asked about the same token within a second of each
 * other at every launch, possibly on different machines, and Discord limits
 * `/users/@me/guilds` per user (seen at one request per ~1.1 s; Discord publishes
 * no number and changes it, so the headers are what count). A `Retry-After` of up
 * to [MAX_RETRY_WAIT_MS] is waited out and the question asked once more; a longer
 * one, a Discord failure and a network error come back as [DiscordRead.NoAnswer].
 *
 * @param log The asking class's logger, so a line says which check asked.
 */
internal class DiscordApi(
    private val httpClient: HttpClient,
    private val apiBase: String,
    private val json: Json,
    private val sleepMs: suspend (Long) -> Unit,
    private val log: Logger,
) {

    /**
     * Asks Discord for [path] with the caller's [token], waiting out and retrying
     * one short rate limit.
     *
     * Every non-success is logged with its status and Discord's rate-limit
     * headers, and never with the token: the path is the only part of the request
     * that is written down.
     */
    suspend fun <T> read(path: String, token: String, serializer: KSerializer<T>): DiscordRead<T> {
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

    /** The body of a Discord 429. */
    @Serializable
    private data class RateLimited(@SerialName("retry_after") val retryAfter: Double)

    companion object {
        /**
         * The longest `Retry-After` waited out inside one request. A launch's
         * requests on two machines are under a second apart, so the wait they
         * cause is about that long; anything much longer is better answered with
         * a 503 than with a request the app sits on.
         */
        const val MAX_RETRY_WAIT_MS = 2_000L
    }
}

/**
 * What a decision about [token] is cached under: the token's SHA-256, in hex.
 *
 * Not `String.hashCode`, which is 32 bits: two tokens that collide would share
 * one cache entry, and the second caller would be handed the first one's grant.
 * Not the token itself either, since this service has no reason to keep borrowed
 * credentials in memory past the call that uses them.
 */
internal fun tokenCacheKey(token: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))
