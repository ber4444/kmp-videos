package com.livingpresence.inner.circle.squared

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.StateRestorationTester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.livingpresence.inner.circle.squared.discord.DiscordIdentity
import com.livingpresence.inner.circle.squared.transcription.TranscriptionSecrets
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

private const val MEMBER_TOKEN = "member-access-token"
private const val MEMBER_VIDEO = "Member talk"
private const val CONCERT = "Spring concert"
private const val CONCERTS_PATH = "/v1/concerts/manifest.txt"
private const val NO_EVENTS = "No events available"
private const val LOAD_TIMEOUT_MS = 10_000L

/**
 * What the app shows when Android hands it back a back stack after process death.
 *
 * Navigation saves its back stack with the activity. When Android kills the app's
 * process in the background and the user returns to the task, the app comes back
 * on the gallery or a player, without the landing page. [StateRestorationTester]
 * replays that save and restore. Clearing
 * [DiscordIdentity] in between stands in for the process that died: the access
 * token is held in memory and nowhere else.
 *
 * The feeds come from a loopback server, so the real Ktor client, feed-policy
 * request and manifest parsing all run without leaving the machine.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppRestorationTest {

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val base: String get() = "http://127.0.0.1:${server.address.port}"

    /** Every path the app asked the server for, in order. */
    private val requests = CopyOnWriteArrayList<String>()

    @Before
    fun startServer() {
        server.createContext("/", ::respond)
        server.start()
        // The feed-policy service and the concert list both hang off this base.
        TranscriptionSecrets.sonioxTokenEndpoint = base
    }

    @After
    fun stopServer() {
        server.stop(0)
        TranscriptionSecrets.sonioxTokenEndpoint = ""
        DiscordIdentity.clear()
        FeedConfig.streamHost = ""
        PublishedFeed.clear()
    }

    @Test
    fun restoredMemberGalleryGoesBackThroughTheLandingPage() = runComposeUiTest {
        lateinit var navController: NavHostController
        val restoration = StateRestorationTester(this)

        // A member who has passed the gate: its token is in memory, and the
        // gallery shows the feed :server issued for it.
        DiscordIdentity.remember(MEMBER_TOKEN)
        restoration.setContent {
            navController = rememberNavController()
            App(navController)
        }
        runOnIdle {
            navController.navigate(AppRoute.Gallery) {
                popUpTo(AppRoute.Landing) { inclusive = true }
            }
        }
        waitUntilExactlyOneExists(hasText(MEMBER_VIDEO), LOAD_TIMEOUT_MS)

        DiscordIdentity.clear()
        restoration.emulateSaveAndRestore()

        // Without a token the restored gallery could only ever be empty. The
        // landing page is what gets a member a token back. No Discord client id
        // is configured here, so there is no stored session to resume and the
        // gate offers to connect; on a device it would sign the member back in
        // and forward to the gallery.
        waitUntilAtLeastOneExists(hasText(NO_EVENTS) or hasText("Connect to Discord"))
        onNodeWithText(NO_EVENTS).assertDoesNotExist()
        onNodeWithText("Connect to Discord").assertIsDisplayed()
        runOnIdle {
            assertEquals(AppRoute.Landing, navController.currentDestination?.route)
            // Landing is all that is left: backing out must not reach the gallery.
            assertEquals(null, navController.previousBackStackEntry)
        }
    }

    @Test
    fun restoredMemberPlayerGoesBackThroughTheLandingPage() = runComposeUiTest {
        lateinit var navController: NavHostController
        val restoration = StateRestorationTester(this)

        DiscordIdentity.remember(MEMBER_TOKEN)
        restoration.setContent {
            navController = rememberNavController()
            App(navController)
        }
        runOnIdle {
            navController.navigate(AppRoute.Gallery) {
                popUpTo(AppRoute.Landing) { inclusive = true }
            }
        }
        waitUntilExactlyOneExists(hasText(MEMBER_VIDEO), LOAD_TIMEOUT_MS)
        onNodeWithText(MEMBER_VIDEO).performClick()
        waitUntil { navController.currentDestination?.route == AppRoute.Player }

        DiscordIdentity.clear()
        restoration.emulateSaveAndRestore()

        // A numbered event's player would have no stream host, and a member
        // extra's would wait for a feed that never comes. Neither is drawn.
        waitUntilExactlyOneExists(hasText("Connect to Discord"))
        runOnIdle {
            assertEquals(AppRoute.Landing, navController.currentDestination?.route)
            assertEquals(null, navController.previousBackStackEntry)
        }
    }

    @Test
    fun restoredConcertsGalleryReloadsTheConcerts() = runComposeUiTest {
        lateinit var navController: NavHostController
        val restoration = StateRestorationTester(this)

        restoration.setContent {
            navController = rememberNavController()
            App(navController)
        }
        onNodeWithText("Concerts").performClick()
        waitUntilExactlyOneExists(hasText(CONCERT), LOAD_TIMEOUT_MS)

        restoration.emulateSaveAndRestore()

        // The concert list needs no sign-in, so the restored gallery stays put
        // and fetches it again rather than bouncing to the landing page.
        waitUntil(timeoutMillis = LOAD_TIMEOUT_MS) { requests.count { it == CONCERTS_PATH } == 2 }
        waitUntilExactlyOneExists(hasText(CONCERT), LOAD_TIMEOUT_MS)
        onNodeWithText("Back").assertIsDisplayed()
        runOnIdle { assertEquals(AppRoute.Gallery, navController.currentDestination?.route) }
    }

    private fun respond(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        requests += path
        val (status, body) = when {
            path == FeedPolicyClient.FEED_POLICY_PATH ->
                if (exchange.requestHeaders.getFirst("Authorization") == "Bearer $MEMBER_TOKEN") {
                    200 to """{"stream_host":"","manifest_url":"$base/members.txt"}"""
                } else {
                    403 to ""
                }
            path == "/members.txt" -> 200 to "$base/vod/member-talk/playlist.m3u8 | $MEMBER_VIDEO\n"
            path == CONCERTS_PATH -> 200 to "$base/vod/spring-concert/playlist.m3u8 | $CONCERT\n"
            path.endsWith("/playlist.m3u8") -> 200 to MASTER_PLAYLIST
            path.endsWith("/chunklist.m3u8") -> 200 to MEDIA_PLAYLIST
            else -> 404 to ""
        }
        val bytes = body.encodeToByteArray()
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    private companion object {
        val MASTER_PLAYLIST = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            chunklist.m3u8
        """.trimIndent()

        val MEDIA_PLAYLIST = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXTINF:10.0,
            segment0.ts
            #EXT-X-ENDLIST
        """.trimIndent()
    }
}
