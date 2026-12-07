package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.livingpresence.inner.circle.squared.discord.DiscordIdentity
import com.livingpresence.inner.circle.squared.transcription.TranscriptionSecrets
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private const val LOAD_TIMEOUT_MS = 10_000L

/**
 * A member whose admission is withdrawn while they are in the gallery.
 *
 * `:server` answers this account's token with a 403, the way it does once the
 * account leaves Apollo or Discord stops accepting the token. The gallery used to
 * draw that as "No events available". It has to say what happened and offer the
 * landing page, whose gate re-checks the stored session.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GalleryRefusalTest {

    /** A feed-policy service that refuses everyone. */
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    /**
     * Where `AndroidDiscordSessionStore` keeps the refresh token. Written directly
     * because the store is private to `androidMain`.
     */
    private val sessionPrefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("discord_session", Context.MODE_PRIVATE)

    @Before
    fun startServer() {
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        server.start()
        TranscriptionSecrets.sonioxTokenEndpoint = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun stopServer() {
        server.stop(0)
        TranscriptionSecrets.sonioxTokenEndpoint = ""
        DiscordIdentity.clear()
        FeedConfig.streamHost = ""
        PublishedFeed.clear()
        sessionPrefs.edit().clear().commit()
    }

    @Test
    fun aRefusedMemberIsToldAndSentBackToTheLandingPage() = runComposeUiTest {
        lateinit var navController: NavHostController
        sessionPrefs.edit().putString("refresh_token", "stored-refresh").commit()
        DiscordIdentity.remember("withdrawn-token")
        setContent {
            navController = rememberNavController()
            App(navController)
        }
        runOnIdle {
            navController.navigate(AppRoute.Gallery) {
                popUpTo(AppRoute.Landing) { inclusive = true }
            }
        }

        waitUntilExactlyOneExists(hasText(FeedRefusedException().message!!, substring = true), LOAD_TIMEOUT_MS)
        onNodeWithText("No events available").assertDoesNotExist()
        onNodeWithText("Retry").assertDoesNotExist()
        onNodeWithText(BACK_TO_SIGN_IN).performClick()

        // No Discord client id is configured here, so the gate has no session to
        // resume and offers to connect. On a device it would refresh the stored
        // session and ask :server again.
        waitUntilExactlyOneExists(hasText("Connect to Discord"))
        runOnIdle {
            assertEquals(AppRoute.Landing, navController.currentDestination?.route)
            assertEquals(null, navController.previousBackStackEntry)
            assertFalse(DiscordIdentity.isConnected, "the refused token is not kept for captions")
            assertEquals(
                "stored-refresh",
                sessionPrefs.getString("refresh_token", null),
                "the stored session is left for the gate to re-check",
            )
        }
        onNodeWithText("Concerts").assertIsDisplayed()
    }
}
