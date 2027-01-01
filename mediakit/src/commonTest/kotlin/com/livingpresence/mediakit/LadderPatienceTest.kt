package com.livingpresence.mediakit

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How long [LadderResolver] waits for the tiers of an overloaded server. In virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class LadderPatienceTest {

    private fun TestScope.resolver(answer: suspend (tier: RenditionTier) -> HttpStatusCode): LadderResolver {
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    val url = request.url.toString()
                    val tier = RenditionTier.entries.last { "event3${it.urlSuffix}/" in url }
                    respond(
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720\nchunklist.m3u8\n",
                        answer(tier),
                    )
                }
            },
        )
        return LadderResolver(HttpClient(engine), MediaKitConfig(host = "https://test.local"))
    }

    @Test
    fun a_healthy_server_costs_no_wait() = runTest {
        val tiers = resolver { HttpStatusCode.OK }.probeRenditions(3).map { it.tier }
        assertEquals(RenditionTier.entries.toList(), tiers)
        assertEquals(0, currentTime)
    }

    @Test
    fun a_missing_tier_costs_no_wait() = runTest {
        val tiers = resolver { if (it == RenditionTier.P360) HttpStatusCode.NotFound else HttpStatusCode.OK }
            .probeRenditions(3).map { it.tier }
        assertEquals(listOf(RenditionTier.P720, RenditionTier.P160, RenditionTier.AUDIO), tiers)
        assertEquals(0, currentTime)
    }

    @Test
    fun a_tier_the_server_was_too_busy_for_is_asked_for_again() = runTest {
        var asked = 0
        val tiers = resolver {
            if (it == RenditionTier.P160 && asked++ < 3) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK
        }.probeRenditions(3).map { it.tier }
        assertEquals(RenditionTier.entries.toList(), tiers)
        assertEquals(1_500, currentTime)
    }

    @Test
    fun a_silent_tier_is_left_out_after_three_seconds_when_there_is_another_low_one() = runTest {
        val tiers = resolver { if (it == RenditionTier.P360) awaitCancellation() else HttpStatusCode.OK }
            .probeRenditions(3).map { it.tier }
        assertEquals(listOf(RenditionTier.P720, RenditionTier.P160, RenditionTier.AUDIO), tiers)
        assertEquals(3_000, currentTime)
    }

    @Test
    fun a_low_tier_is_waited_for_when_there_is_no_other() = runTest {
        val tiers = resolver {
            when (it) {
                RenditionTier.P360 -> awaitCancellation()
                RenditionTier.P160 -> HttpStatusCode.OK.also { delay(6_000) }
                else -> HttpStatusCode.OK
            }
        }.probeRenditions(3).map { it.tier }
        assertEquals(listOf(RenditionTier.P720, RenditionTier.P160, RenditionTier.AUDIO), tiers)
        assertTrue(currentTime in 6_000..6_100, "waited $currentTime")
    }

    @Test
    fun a_server_that_never_answers_is_not_waited_for_beyond_eight_seconds() = runTest {
        assertEquals(emptyList(), resolver { awaitCancellation() }.probeRenditions(3))
        assertEquals(8_000, currentTime)
    }
}
