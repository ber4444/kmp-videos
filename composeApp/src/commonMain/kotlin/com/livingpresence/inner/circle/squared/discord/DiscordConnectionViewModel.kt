package com.livingpresence.inner.circle.squared.discord

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Message shown when the account is not a member of the Apollo guild. */
internal const val NOT_ON_APOLLO_MESSAGE: String = "User must be on the Apollo server"

/**
 * What `:server` said about an account presenting a token.
 *
 * [UNKNOWN] is deliberately not a refusal. The check is server-side now, so an
 * outage would otherwise clear the stored session of every member on their next
 * launch — locking them out of an app they are still entitled to use, and
 * requiring a fresh consent screen to get back in.
 */
internal enum class DiscordAdmission { ADMITTED, REFUSED, UNKNOWN }

private const val NOT_CONFIGURED_MESSAGE =
    "Discord sign-in is not configured for this build."
private const val UNVERIFIED_MESSAGE =
    "Discord sign-in could not be verified. Please try again."
internal const val UNREACHABLE_MESSAGE: String =
    "Could not reach Discord. Check your connection and try again."

/**
 * 4xx answers from Discord's token endpoint that say nothing about the refresh
 * token: a request timeout and a rate limit. Every other 4xx means the token is
 * dead.
 */
private val TRANSIENT_CLIENT_ERRORS = setOf(408, 429)

/** Where the landing screen's Discord gate currently stands. */
internal sealed interface DiscordConnectionState {

    /** Nothing started yet — the connect button is showing. */
    data object Disconnected : DiscordConnectionState

    /** A stored session exists and is being refreshed and re-checked. */
    data class RestoringSession(val displayName: String) : DiscordConnectionState

    /** The browser is open on Discord's consent screen. */
    data object AwaitingAuthorization : DiscordConnectionState

    /** A token came back; the guild list is being checked. */
    data object Verifying : DiscordConnectionState

    /** Authorized *and* on Apollo — the feed is unlocked. */
    data class Connected(val displayName: String) : DiscordConnectionState

    /** Authorized, but the account is not a member of Apollo. */
    data object NotOnApolloServer : DiscordConnectionState

    /**
     * Anything else: denial, config gap, or a network/API failure.
     *
     * @property resumesSession Whether "Try again" resumes the stored session
     *   instead of starting a fresh authorization: true when restoring that
     *   session failed for a reason that may pass, and the session was kept.
     */
    data class Failed(
        val message: String,
        val resumesSession: Boolean = false,
    ) : DiscordConnectionState
}

/**
 * Drives the connect-to-Discord gate: hands out an authorization URL, matches the
 * redirect that comes back, then asks Discord whether the account is on Apollo.
 *
 * The ViewModel never opens a browser or touches a deep link itself — it returns
 * the URL to open from [beginConnect] and is fed redirects through [onRedirect],
 * so all platform plumbing stays at the edges.
 */
internal class DiscordConnectionViewModel(
    private val api: DiscordApi,
    private val sessionStore: DiscordSessionStore = NoOpDiscordSessionStore,
    private val broker: DiscordAuthBroker = DiscordAuthBroker,
    /**
     * The Apollo membership check, which this app does not perform.
     *
     * It used to: the client read the account's guild list and compared it to a
     * configured snowflake. That decided what the UI showed and nothing more —
     * the stream host and the manifest URL it unlocked were compiled into every
     * build, so the check was advice a patched client could ignore. `:server`
     * makes it now, and answers by handing over those addresses or withholding
     * them, which is a decision no client can talk itself out of.
     *
     * Required rather than defaulted: there is no safe stand-in. A default that
     * admitted everyone would silently remove the gate, and one that refused
     * everyone would silently break sign-in.
     */
    private val admit: suspend (accessToken: String) -> DiscordAdmission,
) : ViewModel() {

    /** The session found at construction, if any. Consumed once by [restoreSession]. */
    private val storedSession: DiscordSession? =
        if (DiscordConfig.isConfigured) sessionStore.load() else null

    // Starting in RestoringSession rather than flipping to it from an effect keeps
    // a returning user from seeing the connect button flash on every cold start.
    private val _state = MutableStateFlow<DiscordConnectionState>(
        storedSession
            ?.let { DiscordConnectionState.RestoringSession(it.displayName) }
            ?: DiscordConnectionState.Disconnected,
    )
    val state: StateFlow<DiscordConnectionState> = _state.asStateFlow()

    /** Guards against a recomposition kicking off a second restore. */
    private var restoreStarted = false

    /**
     * Starts an authorization and returns the URL the caller should open, or null
     * when this build has no Discord application configured.
     */
    fun beginConnect(): String? {
        if (!DiscordConfig.isConfigured) {
            _state.value = DiscordConnectionState.Failed(NOT_CONFIGURED_MESSAGE)
            return null
        }
        val authState = DiscordAuth.newState()
        val codeVerifier = DiscordAuth.newCodeVerifier()
        broker.startAuthorization(state = authState, codeVerifier = codeVerifier)
        _state.value = DiscordConnectionState.AwaitingAuthorization
        return DiscordAuth.authorizeUrl(
            clientId = DiscordConfig.clientId,
            redirectUri = DiscordConfig.redirectUri,
            state = authState,
            codeChallenge = DiscordAuth.codeChallenge(codeVerifier),
        )
    }

    /**
     * Refreshes a stored session and re-checks Apollo membership, so a returning
     * user goes straight to the feed. No-op when there is nothing stored.
     *
     * Membership is re-verified on every launch rather than trusting a "was a
     * member once" flag: someone who leaves Apollo should lose access at the next
     * launch, not keep it forever.
     */
    fun restoreSession() {
        val session = storedSession
        if (session == null || restoreStarted) {
            return
        }
        restoreStarted = true
        restore(session)
    }

    /**
     * "Try again" on a [DiscordConnectionState.Failed] screen.
     *
     * After a restore that failed for a reason that may pass, this runs the
     * restore again: the session was kept for exactly this, and sending the
     * member through Discord's consent screen instead would ask them to re-grant
     * what they already granted, to get past what was most likely a dropped
     * connection or a busy server. Everything else needs a fresh authorization,
     * so this starts one and returns its URL, as [beginConnect] does. That
     * includes a restore whose session has gone from the store since.
     *
     * @return The URL to open, or null when there is none to open.
     */
    fun retry(): String? {
        val failure = _state.value as? DiscordConnectionState.Failed ?: return null
        val session = if (failure.resumesSession && DiscordConfig.isConfigured) {
            sessionStore.load()
        } else {
            null
        }
        if (session == null) {
            return beginConnect()
        }
        restore(session)
        return null
    }

    private fun restore(session: DiscordSession) {
        _state.value = DiscordConnectionState.RestoringSession(session.displayName)
        viewModelScope.launch {
            _state.value = try {
                val token = api.refreshAccessToken(session.refreshToken)
                // Discord rotates the refresh token on every refresh, and the one
                // just spent stops working. Store its successor before anything
                // else can fail, or a session that is "kept" through a failure
                // below holds a dead token, and the retry this screen offers ends
                // at the connect button instead.
                token.refreshToken?.let { sessionStore.save(session.copy(refreshToken = it)) }
                persist(token, fallbackRefreshToken = session.refreshToken, resuming = true)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: DiscordApiException) {
                // A 4xx means the refresh token is revoked or expired — the
                // session is genuinely dead, so drop it and show the connect
                // button rather than an error the user can do nothing about. A
                // rate limit or a timeout says nothing about the token.
                if (error.status in 400..499 && error.status !in TRANSIENT_CLIENT_ERRORS) {
                    sessionStore.clear()
                    DiscordIdentity.clear()
                    DiscordConnectionState.Disconnected
                } else {
                    DiscordConnectionState.Failed(
                        message = error.message ?: UNREACHABLE_MESSAGE,
                        resumesSession = true,
                    )
                }
            } catch (error: Throwable) {
                // Offline or DNS failure: the session may still be good, so keep it
                // and let the user retry instead of forcing a re-authorization.
                DiscordConnectionState.Failed(
                    message = error.message ?: UNREACHABLE_MESSAGE,
                    resumesSession = true,
                )
            }
        }
    }

    /** Returns to the initial state so the user can try again. */
    fun reset() {
        broker.finishAuthorization()
        broker.consumeRedirect()
        _state.value = DiscordConnectionState.Disconnected
    }

    /**
     * Handles a redirect URI delivered by a platform entry point. Consumes it from
     * the broker first so a recomposition cannot process the same token twice.
     */
    fun onRedirect(redirectUri: String) {
        broker.consumeRedirect()
        when (val redirect = DiscordAuth.parseRedirect(redirectUri)) {
            is DiscordRedirect.Code -> onAuthorizationCode(redirect)
            is DiscordRedirect.Denied -> {
                broker.finishAuthorization()
                _state.value = DiscordConnectionState.Failed(denialMessage(redirect))
            }
            // Some unrelated deep link reached us — leave the screen as it was.
            DiscordRedirect.Unrecognized -> Unit
        }
    }

    private fun onAuthorizationCode(redirect: DiscordRedirect.Code) {
        val expectedState = broker.pendingAuthState
        val codeVerifier = broker.pendingCodeVerifier
        // A redirect whose `state` does not match the one we sent did not come
        // from an authorization this app started, so the code is not ours to use.
        if (expectedState == null || redirect.state != expectedState || codeVerifier == null) {
            broker.finishAuthorization()
            _state.value = DiscordConnectionState.Failed(UNVERIFIED_MESSAGE)
            return
        }
        broker.finishAuthorization()
        verifyApolloMembership(code = redirect.code, codeVerifier = codeVerifier)
    }

    private fun verifyApolloMembership(code: String, codeVerifier: String) {
        _state.value = DiscordConnectionState.Verifying
        viewModelScope.launch {
            _state.value = try {
                persist(api.exchangeCode(code = code, codeVerifier = codeVerifier))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                DiscordConnectionState.Failed(error.message ?: UNREACHABLE_MESSAGE)
            }
        }
    }

    /**
     * Puts [token] to the admission check and, when the account is let in, stores
     * the session so the next launch skips the consent screen.
     *
     * Nothing is stored for an account that is turned away: there is no access to
     * resume, and a saved token would only be a credential sitting on disk for no
     * reason. An account whose standing is merely *unknown* keeps what it had —
     * see [DiscordAdmission].
     *
     * @param fallbackRefreshToken kept when Discord omits a rotated token from
     *   the response, so a refresh never leaves the session without one.
     * @param resuming Whether [token] came from refreshing a stored session, so
     *   an unknown answer can be retried by resuming it.
     */
    private suspend fun persist(
        token: DiscordAccessToken,
        fallbackRefreshToken: String? = null,
        resuming: Boolean = false,
    ): DiscordConnectionState {
        val user = api.currentUser(token.accessToken)
        when (admit(token.accessToken)) {
            DiscordAdmission.REFUSED -> {
                sessionStore.clear()
                DiscordIdentity.clear()
                return DiscordConnectionState.NotOnApolloServer
            }
            // Leave the session alone and let the user retry: this is the same
            // "we could not tell" that a Discord outage produces, and it must not
            // become an eviction. A fresh authorization stored nothing yet, so
            // its retry has to go back through Discord.
            DiscordAdmission.UNKNOWN -> return DiscordConnectionState.Failed(
                message = UNREACHABLE_MESSAGE,
                resumesSession = resuming,
            )
            DiscordAdmission.ADMITTED -> Unit
        }
        // Held for the session so the caption path can present it to :server, which
        // re-checks it there. Recorded only after admission, so the token of an
        // account that was turned away is never retained.
        DiscordIdentity.remember(token.accessToken)
        val refreshToken = token.refreshToken ?: fallbackRefreshToken
        if (refreshToken != null) {
            sessionStore.save(
                DiscordSession(refreshToken = refreshToken, displayName = user.displayName),
            )
        }
        return DiscordConnectionState.Connected(user.displayName)
    }

    private fun denialMessage(redirect: DiscordRedirect.Denied): String = when (redirect.error) {
        "access_denied" -> "Discord authorization was cancelled."
        else -> redirect.description ?: "Discord rejected the sign-in (${redirect.error})."
    }
}
