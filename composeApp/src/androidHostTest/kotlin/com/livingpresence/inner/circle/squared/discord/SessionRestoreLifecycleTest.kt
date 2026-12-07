package com.livingpresence.inner.circle.squared.discord

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.Lifecycle
import com.livingpresence.inner.circle.squared.RestoreStoredSession
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val STORED_REFRESH = "stored-refresh"
private const val ROTATED_REFRESH = "rotated-refresh"
private const val DISPLAY_NAME = "Member"

/**
 * The landing gate spends the stored refresh token only once the app is on
 * screen, and only once.
 *
 * Discord rotates the refresh token on every refresh. A refresh sent from a
 * launch that is already off screen can lose its reply to Android's network
 * cut-off for apps with no visible activity, and with it the only working token.
 * These tests host the gate in a real activity and drive that activity's
 * lifecycle, so what the gate waits for is what `MainActivity` reports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionRestoreLifecycleTest {

    /** Every refresh token Discord was handed, in order. */
    private val presented = mutableListOf<String>()

    /** Discord's answer to the refresh, held back until a test releases it. */
    private val refreshReply = CompletableDeferred<String>()

    private val api = DiscordApi(
        HttpClient(MockEngine) {
            engine {
                // Answer on the calling thread, so a refresh the gate lets through
                // is recorded before the lifecycle call that let it through
                // returns, and "nothing was sent" is not a matter of timing.
                dispatcher = Dispatchers.Unconfined
                addHandler { request ->
                    if (request.url.encodedPath.endsWith("/oauth2/token")) {
                        val form = (request.body as FormDataContent).formData
                        presented += form["refresh_token"].orEmpty()
                        json(refreshReply.await())
                    } else {
                        json("""{"id":"1","username":"member","global_name":"$DISPLAY_NAME"}""")
                    }
                }
            }
        },
    )

    private val store = InMemorySessionStore(DiscordSession(STORED_REFRESH, DISPLAY_NAME))

    /** The activity hosting the gate, torn down after each test. */
    private var activity: ActivityController<ComponentActivity>? = null

    @Before
    fun setUp() {
        DiscordConfig.clientId = "test-client"
    }

    @After
    fun tearDown() {
        // Lets a restore still waiting on Discord finish instead of leaking.
        refreshReply.complete(tokenJson(ROTATED_REFRESH))
        // Down to DESTROYED with nothing left queued: Compose's main-thread
        // dispatcher outlives a Robolectric test, and a dispatch still pending when
        // the looper is reset keeps the next test's effects from ever running.
        activity?.let { controller ->
            val state = controller.get().lifecycle.currentState
            if (state.isAtLeast(Lifecycle.State.RESUMED)) controller.pause()
            if (state.isAtLeast(Lifecycle.State.STARTED)) controller.stop()
            controller.destroy()
            settle()
        }
        DiscordConfig.clientId = ""
        DiscordIdentity.clear()
    }

    /**
     * The launch that lost a session on 2026-12-07: the system created the
     * activity and stopped it about 60 ms later as the screen went to sleep. The
     * window is added on resume, but a pause and stop already queued run before
     * its first traversal, which is what attaches the window and composes it. So
     * the gate's effect starts in a stopped activity.
     */
    @Test
    fun aLaunchStoppedBeforeItComposesWaitsForTheResume() {
        val viewModel = restoringViewModel()
        val activity = gatedActivity(viewModel)

        activity.start().resume().pause().stop()
        activity.visible() // the first traversal attaches the window: composition
        settle()
        assertEquals(emptyList(), presented, "a stopped activity spends no refresh token")
        // The gate shows "Welcome back" while it waits, never the connect button.
        assertEquals(DiscordConnectionState.RestoringSession(DISPLAY_NAME), viewModel.state.value)

        activity.restart()
        settle()
        assertEquals(emptyList(), presented, "started is not on screen: it may be a step from stopped")

        activity.resume()
        settle()
        assertEquals(listOf(STORED_REFRESH), presented, "on screen: one refresh")

        activity.pause().stop().restart().resume()
        settle()
        assertEquals(listOf(STORED_REFRESH), presented, "a later resume does not refresh again")
    }

    /** The ordinary cold start: the restore starts as soon as the app is up. */
    @Test
    fun aNormalLaunchRestoresAtOnce() {
        val viewModel = restoringViewModel()
        gatedActivity(viewModel).start().resume().visible()
        settle()

        assertEquals(listOf(STORED_REFRESH), presented)
    }

    /**
     * A restore already in flight when the app leaves the screen goes on. Discord
     * may have rotated the token already, so the reply is the only place the new
     * one exists, and it is stored even though the activity is stopped by then.
     */
    @Test
    fun aRestoreInFlightFinishesAfterTheAppLeavesTheScreen() {
        val viewModel = restoringViewModel()
        val activity = gatedActivity(viewModel).start().resume().visible()
        settle()
        assertEquals(listOf(STORED_REFRESH), presented)

        activity.pause().stop()
        settle()
        refreshReply.complete(tokenJson(ROTATED_REFRESH))
        settle()

        assertEquals(DiscordConnectionState.Connected(DISPLAY_NAME), viewModel.state.value)
        assertEquals(ROTATED_REFRESH, store.session?.refreshToken)
    }

    private fun restoringViewModel(): DiscordConnectionViewModel {
        val viewModel = DiscordConnectionViewModel(
            api = api,
            sessionStore = store,
            admit = { DiscordAdmission.ADMITTED },
        )
        assertTrue(viewModel.state.value is DiscordConnectionState.RestoringSession)
        return viewModel
    }

    /** A created activity whose content is the gate, as `MainActivity` sets its own. */
    private fun gatedActivity(
        viewModel: DiscordConnectionViewModel,
    ): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        controller.get().setContent { RestoreStoredSession(viewModel) }
        activity = controller
        return controller
    }

    /**
     * Runs what the main looper has queued. The gate's effect resumes through
     * Compose's dispatcher, which posts to the looper, and Robolectric's lifecycle
     * calls can return before that post runs. Without this, "no refresh yet"
     * would pass for a refresh that is merely queued.
     */
    private fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private fun tokenJson(refresh: String): String =
        """{"access_token":"access","token_type":"Bearer","expires_in":604800,"refresh_token":"$refresh"}"""

    private class InMemorySessionStore(var session: DiscordSession?) : DiscordSessionStore {
        override fun save(session: DiscordSession) {
            this.session = session
        }

        override fun load(): DiscordSession? = session

        override fun clear() {
            session = null
        }
    }
}
