package com.livingpresence.inner.circle.squared.discord

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val STORED_REFRESH = "stored-refresh"
private const val DISPLAY_NAME = "Member"

/**
 * The landing gate's "Try again", and the rules about when a stored session may
 * be dropped.
 *
 * A failed restore keeps the session, and "Try again" has to resume it. Sending
 * a member through Discord's consent screen to get past a dropped connection, or
 * a `:server` that could not get an answer out of Discord, asks them to re-grant
 * what they already granted. Only a refusal, or a refresh token Discord no longer
 * accepts, clears the session.
 */
@OptIn(ExperimentalCoroutinesApi::class) // Dispatchers.setMain / UnconfinedTestDispatcher
class DiscordConnectionViewModelTest {

    /** Every refresh token Discord was handed, in order. */
    private val presented = mutableListOf<String>()

    /** How Discord answers each refresh, in order. */
    private val refreshAnswers = ArrayDeque<MockRequestHandleScope.() -> HttpResponseData>()

    /** How `:server` answers each admission, in order. */
    private val admissions = ArrayDeque<DiscordAdmission>()

    private val api = DiscordApi(
        HttpClient(
            MockEngine { request ->
                if (request.url.encodedPath.endsWith("/oauth2/token")) {
                    val form = (request.body as FormDataContent).formData
                    if (form["grant_type"] == "refresh_token") {
                        presented += form["refresh_token"].orEmpty()
                        refreshAnswers.removeFirst()(this)
                    } else {
                        token(access = "consent-access", refresh = "consent-refresh")
                    }
                } else {
                    json("""{"id":"1","username":"member","global_name":"$DISPLAY_NAME"}""")
                }
            },
        ),
    )

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        DiscordConfig.clientId = "test-client"
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        DiscordConfig.clientId = ""
        DiscordIdentity.clear()
        DiscordAuthBroker.finishAuthorization()
        DiscordAuthBroker.consumeRedirect()
    }

    @Test
    fun tryAgainAfterAnUnreachableDiscordResumesTheStoredSession() = runTest {
        val store = MemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))
        refreshAnswers += { throw IOException("Unable to resolve host") }
        val vm = restoring(store)

        val failure = vm.awaitSettled()
        assertTrue(failure is DiscordConnectionState.Failed && failure.resumesSession)
        assertEquals(STORED_REFRESH, store.session?.refreshToken, "a dropped connection keeps the session")

        refreshAnswers += { token(access = "second-access", refresh = "second-refresh") }
        admissions += DiscordAdmission.ADMITTED
        assertNull(vm.retry(), "no consent screen to open")
        assertNull(DiscordAuthBroker.pendingAuthState, "no authorization was started")

        assertEquals(DiscordConnectionState.Connected(DISPLAY_NAME), vm.awaitSettled())
        assertEquals(listOf(STORED_REFRESH, STORED_REFRESH), presented)
        assertEquals("second-refresh", store.session?.refreshToken)
        assertEquals("second-access", DiscordIdentity.accessToken)
    }

    /**
     * Discord answers a refresh and rotates the refresh token, then `:server`
     * cannot say whether the account is on Apollo. The session is kept, and it
     * has to be kept with the *new* token: the old one is spent, and a retry that
     * presented it would be refused and end at the connect button.
     */
    @Test
    fun anUnknownAnswerKeepsTheRotatedTokenAndTryAgainPresentsIt() = runTest {
        val store = MemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))
        refreshAnswers += { token(access = "first-access", refresh = "rotated-refresh") }
        admissions += DiscordAdmission.UNKNOWN
        val vm = restoring(store)

        assertEquals(
            DiscordConnectionState.Failed(UNREACHABLE_MESSAGE, resumesSession = true),
            vm.awaitSettled(),
        )
        assertEquals("rotated-refresh", store.session?.refreshToken)
        assertFalse(DiscordIdentity.isConnected, "an account not yet admitted holds no token")

        refreshAnswers += { token(access = "second-access", refresh = "second-refresh") }
        admissions += DiscordAdmission.ADMITTED
        assertNull(vm.retry())

        assertEquals(DiscordConnectionState.Connected(DISPLAY_NAME), vm.awaitSettled())
        assertEquals(listOf(STORED_REFRESH, "rotated-refresh"), presented)
        assertEquals("second-refresh", store.session?.refreshToken)
    }

    /** A busy Discord says nothing about the refresh token: no eviction. */
    @Test
    fun aDiscordServerErrorOrRateLimitKeepsTheSession() = runTest {
        for (status in listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.TooManyRequests)) {
            val store = MemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))
            refreshAnswers += { respond(content = "", status = status) }
            val vm = restoring(store)

            val failure = vm.awaitSettled()
            assertTrue(
                failure is DiscordConnectionState.Failed && failure.resumesSession,
                "$status should be retryable, was $failure",
            )
            assertEquals(STORED_REFRESH, store.session?.refreshToken, "$status kept the session")
        }
    }

    @Test
    fun aRefusalOnTryAgainClearsTheSession() = runTest {
        val store = MemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))
        refreshAnswers += { throw IOException("Connection reset") }
        val vm = restoring(store)
        vm.awaitSettled()

        refreshAnswers += { token(access = "second-access", refresh = "second-refresh") }
        admissions += DiscordAdmission.REFUSED
        vm.retry()

        assertEquals(DiscordConnectionState.NotOnApolloServer, vm.awaitSettled())
        assertNull(store.session)
        assertFalse(DiscordIdentity.isConnected)
    }

    /** The existing rule: a refresh token Discord rejects is a dead session. */
    @Test
    fun aRevokedRefreshTokenStillDropsTheSession() = runTest {
        val store = MemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))
        refreshAnswers += {
            respond(content = """{"error":"invalid_grant"}""", status = HttpStatusCode.BadRequest)
        }
        val vm = restoring(store)

        assertEquals(DiscordConnectionState.Disconnected, vm.awaitSettled())
        assertNull(store.session)
    }

    /**
     * A fresh authorization stores nothing until the account is admitted, so
     * when `:server` cannot answer there is no session to resume: the only way
     * to try again is through Discord.
     */
    @Test
    fun tryAgainAfterAFreshAuthorizationStartsAnother() = runTest {
        val store = MemorySessionStore(null)
        val vm = DiscordConnectionViewModel(api, store, admit = { admissions.removeFirst() })
        assertEquals(DiscordConnectionState.Disconnected, vm.state.value)

        assertNotNull(vm.beginConnect())
        val authState = assertNotNull(DiscordAuthBroker.pendingAuthState)
        admissions += DiscordAdmission.UNKNOWN
        vm.onRedirect("${DiscordConfig.redirectUri}?code=a-code&state=$authState")

        assertEquals(DiscordConnectionState.Failed(UNREACHABLE_MESSAGE), vm.awaitSettled())
        assertNull(store.session)

        val url = assertNotNull(vm.retry(), "a consent screen to open")
        assertTrue(url.startsWith("https://discord.com/"), url)
        assertEquals(DiscordConnectionState.AwaitingAuthorization, vm.state.value)
        assertTrue(presented.isEmpty())
    }

    /** Signed out elsewhere since the failure: nothing left to resume. */
    @Test
    fun tryAgainWithTheSessionGoneStartsAFreshAuthorization() = runTest {
        val store = MemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))
        refreshAnswers += { throw IOException("Connection reset") }
        val vm = restoring(store)
        vm.awaitSettled()

        store.clear()

        assertNotNull(vm.retry())
        assertEquals(DiscordConnectionState.AwaitingAuthorization, vm.state.value)
        assertEquals(listOf(STORED_REFRESH), presented)
    }

    private fun restoring(store: DiscordSessionStore): DiscordConnectionViewModel =
        DiscordConnectionViewModel(api, store, admit = { admissions.removeFirst() })
            .also { it.restoreSession() }

    /**
     * The state once the gate stops working. The mock engine answers off the test
     * thread, so the restore finishes asynchronously.
     */
    private suspend fun DiscordConnectionViewModel.awaitSettled(): DiscordConnectionState =
        state.first {
            it !is DiscordConnectionState.RestoringSession && it !is DiscordConnectionState.Verifying
        }

    private fun MockRequestHandleScope.token(access: String, refresh: String) =
        json("""{"access_token":"$access","token_type":"Bearer","expires_in":604800,"refresh_token":"$refresh"}""")

    private fun MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )
}

private class MemorySessionStore(var session: DiscordSession?) : DiscordSessionStore {
    override fun save(session: DiscordSession) {
        this.session = session
    }

    override fun load(): DiscordSession? = session

    override fun clear() {
        session = null
    }
}
