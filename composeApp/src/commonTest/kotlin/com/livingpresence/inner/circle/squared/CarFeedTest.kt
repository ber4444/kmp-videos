package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class CarFeedTest {

    private val member = EventInfo(7, isLive = true, durationMs = 0, title = "Members", streamUrl = "https://streams.example/7.m3u8")
    private val played = mutableListOf<Pair<EngineItem, Boolean>>()
    private var lastPlayed: Int? = null

    private val feed = CarFeed(
        catalog = CarCatalog(
            HttpClient(MockEngine { respond("https://streams.example/a.m3u8 Spring concert\n") }),
            concertsManifestUrl = { "https://tokens.example/v1/concerts/manifest.txt" },
        ),
        lastPlayed = { lastPlayed },
        play = { item, wantVideo -> played += item to wantVideo },
    )

    @AfterTest
    fun tearDown() = PublishedFeed.clear()

    @Test
    fun theCarListsWhatTheGalleryShows() = runTest {
        PublishedFeed.publish(listOf(member))
        assertEquals(listOf(member), feed.events())
    }

    @Test
    fun withNoGalleryItListsThePublicConcerts() = runTest {
        val concerts = feed.events()
        assertEquals(listOf("Spring concert"), concerts.map { it.title })
        assertTrue(concerts.all { it.eventNumber >= FeedConfig.CONCERT_EVENT_NUMBER_BASE })
    }

    @Test
    fun aRowPlaysItsStream() = runTest {
        PublishedFeed.publish(listOf(member))
        assertTrue(feed.play(7, wantVideo = true))
        assertEquals(listOf(EngineItem(member.streamUrl, "Members", 7) to true), played)
    }

    /** So that the player can tell it from an older concert at the address that was downloaded. */
    @Test
    fun aRowSaysWhichRecordingItPlays() = runTest {
        PublishedFeed.publish(listOf(member.copy(isLive = false, durationMs = 60_000)))
        assertTrue(feed.play(7, wantVideo = true))
        assertEquals(60_000, played.single().first.recordingMs)
    }

    @Test
    fun aRowThatHasGoneDoesNotPlay() = runTest {
        PublishedFeed.publish(listOf(member))
        assertFalse(feed.play(8, wantVideo = false))
        assertEquals(emptyList(), played)
    }

    @Test
    fun whatWasPlayedLastResumes() = runTest {
        PublishedFeed.publish(listOf(member))
        lastPlayed = 7
        assertTrue(feed.resume(wantVideo = false))
        assertEquals(listOf(7), played.map { it.first.eventNumber })
    }

    @Test
    fun aMembersEventDoesNotResumeAfterSigningOut() = runTest {
        PublishedFeed.publish(listOf(member))
        lastPlayed = 7
        PublishedFeed.clear()
        assertFalse(feed.resume(wantVideo = false))
        assertEquals(emptyList(), played)
    }

    @Test
    fun withNothingPlayedYetNothingResumes() = runTest { assertFalse(feed.resume(wantVideo = false)) }
}
