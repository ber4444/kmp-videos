package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.condition
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import org.slf4j.event.Level
import kotlin.time.Duration.Companion.seconds

/** The route the apps call. Mirrored by `SonioxKeyProvider` in `composeApp`. */
const val TEMPORARY_KEY_PATH = "/v1/soniox/temporary-key"

/** The route the apps call for their feed policy. Mirrored by `FeedPolicyClient`. */
const val FEED_POLICY_PATH = "/v1/feed/policy"

/** A refusal the client can render or retry against. Never carries provider detail. */
@Serializable
data class ErrorResponse(val error: String)

fun main() {
    val config = ServerConfig.fromEnvironment()
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") {
        module(config)
    }.start(wait = true)
}

fun Application.module(
    config: ServerConfig,
    httpClient: HttpClient = HttpClient(CIO),
    authorizer: Authorizer = DiscordGuildAuthorizer(
        httpClient = httpClient,
        guildId = config.apolloGuildId,
        testUserIds = config.testUserIds,
    ),
    feedPolicy: FeedPolicyResolver = DiscordFeedPolicyResolver(
        httpClient = httpClient,
        guildId = config.apolloGuildId,
        streamHost = config.streamHost,
        extraVideosUrl = config.extraVideosUrl,
        testUserIds = config.testUserIds,
        demoVideosUrl = config.demoVideosUrl,
    ),
    concerts: ConcertCatalog = ConcertCatalog(httpClient, config.concertsManifestUrl),
    upcomingConcerts: UpcomingConcerts = UpcomingConcerts(httpClient, config.concertCalendarUrls),
) {
    val tokens = SonioxTokenService(httpClient, config)
    // Made from the key this service can't boot without, so both machines sign alike
    // and there is no second secret to set. A new Soniox key ends the links that
    // open players hold: opening the concert again gets new ones.
    val concertRelay = ConcertRelay(httpClient, concerts, linkSecret = config.sonioxApiKey)
    val logger = log

    install(ContentNegotiation) { json() }

    install(CallLogging) {
        level = Level.INFO
        // The default format logs the full URI. This service has no query string
        // worth recording and one that would be worth *not* recording if it ever
        // grew one, so the line is reduced to method, path and status.
        // Concert segments arrive every few seconds per viewer, and the privacy
        // policy says this service does not record which concert anyone watches.
        filter { call -> !call.request.local.uri.startsWith(CONCERTS_RELAY_PREFIX) }
        format { call ->
            "${call.request.local.method.value} ${call.request.local.uri} -> ${call.response.status()}"
        }
    }

    // Concert playlists only. A recorded concert's playlist lists thousands of
    // nearly identical segment names, so gzip shrinks it about 15 times (104 KB
    // to 7 KB for a 720p one), and a player can't start until it has the whole
    // file. Segments are left alone: video and audio are already compressed, and
    // they are served with range requests. Clients that don't ask for gzip get
    // the playlist as before.
    install(Compression) {
        gzip {
            condition { isConcertPlaylist() }
            minimumSize(MIN_COMPRESSED_PLAYLIST_BYTES)
        }
    }

    if (config.allowedOrigins.isNotEmpty()) {
        install(CORS) {
            config.allowedOrigins.forEach { origin ->
                val scheme = origin.substringBefore("://", missingDelimiterValue = "https")
                allowHost(origin.substringAfter("://"), schemes = listOf(scheme))
            }
            allowMethod(HttpMethod.Post)
            // The feed policy route. Ktor allows GET by default, but stating it
            // keeps the two routes the web build needs visible in one place
            // rather than one of them resting on a plugin default.
            allowMethod(HttpMethod.Get)
            allowHeader(HttpHeaders.ContentType)
            // The wasmJs build sends its Discord token here. Without this the
            // browser's preflight fails and the web build cannot mint at all —
            // while the native apps, which do not preflight, keep working, so the
            // omission would only ever show up on one target.
            allowHeader(HttpHeaders.Authorization)
        }
    }

    install(RateLimit) {
        register(RateLimitName(TEMPORARY_KEY_LIMIT)) {
            rateLimiter(
                limit = config.rateLimit,
                refillPeriod = config.rateLimitRefillSeconds.seconds,
            )
            requestKey { call -> call.clientKey() }
        }
        // Its own bucket, on the same budget. Sharing one with the caption route
        // would let a gallery that reloads on every launch eat the allowance a
        // long video's reconnects need, and the two have no reason to compete.
        register(RateLimitName(FEED_POLICY_LIMIT)) {
            rateLimiter(
                limit = config.rateLimit,
                refillPeriod = config.rateLimitRefillSeconds.seconds,
            )
            requestKey { call -> call.clientKey() }
        }
        register(RateLimitName(CONCERTS_LIMIT)) {
            rateLimiter(
                limit = config.rateLimit,
                refillPeriod = config.rateLimitRefillSeconds.seconds,
            )
            requestKey { call -> call.clientKey() }
        }
        // Asked together with the list each time, so sharing its bucket would halve
        // how often a viewer can refresh.
        register(RateLimitName(UPCOMING_CONCERTS_LIMIT)) {
            rateLimiter(
                limit = config.rateLimit,
                refillPeriod = config.rateLimitRefillSeconds.seconds,
            )
            requestKey { call -> call.clientKey() }
        }
        // A player fetches a playlist and a segment every few seconds, and a
        // download fetches segments as fast as the connection allows, so this
        // bucket is per minute and far larger than the others.
        register(RateLimitName(CONCERT_RELAY_LIMIT)) {
            rateLimiter(limit = config.relayRateLimit, refillPeriod = 60.seconds)
            requestKey { call -> call.clientKey() }
        }
    }

    install(StatusPages) {
        exception<SonioxException> { call, cause ->
            // Soniox's own status is not the client's status: a rejected *server*
            // key is a 401 from Soniox and a 502 to the app, because the app did
            // nothing wrong and retrying with different input cannot help.
            logger.error("Minting a temporary key failed: ${cause.message}")
            call.respond(
                HttpStatusCode.BadGateway,
                ErrorResponse("Could not obtain a transcription key right now."),
            )
        }
        exception<Throwable> { call, cause ->
            logger.error("Unhandled failure on ${call.request.local.uri}", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse("Unexpected server error."),
            )
        }
    }

    routing {
        // Unlimited and unauthenticated on purpose: Fly's health check calls it.
        get("/health") { call.respond(HttpStatusCode.OK, mapOf("status" to "ok")) }

        rateLimit(RateLimitName(TEMPORARY_KEY_LIMIT)) {
            // A 403 stops the app's caption loop for good; a 503 is retried like a
            // dropped socket. A rate-limited Discord is the second, never the first.
            post(TEMPORARY_KEY_PATH) {
                when (val decision = authorizer.authorize(call)) {
                    is AuthorizationDecision.Denied ->
                        call.respond(HttpStatusCode.Forbidden, ErrorResponse(decision.reason))
                    is AuthorizationDecision.Unavailable ->
                        call.respondUnavailable(decision.reason, decision.retryAfterSeconds)
                    AuthorizationDecision.Allowed ->
                        call.respond(HttpStatusCode.Created, tokens.mint())
                }
            }
        }

        rateLimit(RateLimitName(FEED_POLICY_LIMIT)) {
            // What the caller may watch. A 200 says "you are allowed a feed" and
            // describes it; the app treats a 403 as the gate refusing, which is
            // what lets a review account in without the apps carrying the list.
            // A 503 is "ask again": the app keeps the session and offers a retry,
            // so it must never stand in for a refusal or a refusal for it.
            get(FEED_POLICY_PATH) {
                when (val decision = feedPolicy.resolve(call)) {
                    is FeedDecision.Denied ->
                        call.respond(HttpStatusCode.Forbidden, ErrorResponse(decision.reason))
                    is FeedDecision.Unavailable ->
                        call.respondUnavailable(decision.reason, decision.retryAfterSeconds)
                    is FeedDecision.Granted ->
                        call.respond(HttpStatusCode.OK, decision.policy)
                }
            }
        }

        // Public by design: Concerts is the option for viewers without an account.
        rateLimit(RateLimitName(CONCERTS_LIMIT)) {
            get(CONCERTS_MANIFEST_PATH) { concertRelay.respondManifest(call) }
        }
        rateLimit(RateLimitName(UPCOMING_CONCERTS_LIMIT)) {
            get(UPCOMING_CONCERTS_PATH) { call.respondUpcomingConcerts(upcomingConcerts) }
        }
        rateLimit(RateLimitName(CONCERT_RELAY_LIMIT)) {
            get("$CONCERTS_RELAY_PREFIX/{path...}") {
                concertRelay.relay(call, call.parameters.getAll("path").orEmpty())
            }
        }
    }
}

private const val TEMPORARY_KEY_LIMIT = "temporary-key"
private const val FEED_POLICY_LIMIT = "feed-policy"
private const val CONCERTS_LIMIT = "concerts"
private const val UPCOMING_CONCERTS_LIMIT = "upcoming-concerts"
private const val CONCERT_RELAY_LIMIT = "concert-relay"

/** Below this a playlist is a few lines, and gzip would save little or nothing. */
private const val MIN_COMPRESSED_PLAYLIST_BYTES = 1024L

/** A playlist served by the concert relay. */
private fun ApplicationCall.isConcertPlaylist(): Boolean {
    val path = request.path()
    return path.startsWith("$CONCERTS_RELAY_PREFIX/") && path.endsWith(".m3u8")
}

/**
 * A 503 for a question Discord did not answer, with Discord's `Retry-After` when
 * it gave one. Both Discord-backed routes answer it the same way.
 */
private suspend fun ApplicationCall.respondUnavailable(reason: String, retryAfterSeconds: Long?) {
    retryAfterSeconds?.let { response.headers.append(HttpHeaders.RetryAfter, it.toString()) }
    respond(HttpStatusCode.ServiceUnavailable, ErrorResponse(reason))
}

/**
 * The identity the rate limiter counts against.
 *
 * Behind Fly's proxy every request arrives from the same edge address, so keying
 * on `remoteHost` would collapse all users into one bucket and turn the limiter
 * into a global cap that the first busy viewer exhausts for everyone. `Fly-Client-IP`
 * is set by the proxy itself and cannot be spoofed by the caller; the
 * `X-Forwarded-For` fallback exists for running behind something else, and is only
 * trusted because nothing in front of this service accepts a client-supplied one.
 */
internal fun ApplicationCall.clientKey(): String =
    request.headers["Fly-Client-IP"]
        ?: request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }
        ?: request.origin.remoteHost
