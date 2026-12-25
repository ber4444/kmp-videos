package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private const val CALENDAR = "https://site.example/calendar"
private const val HOME = "https://site.example/"

/** Thursday, December 24, 2026, noon in California. */
private val NOW = Instant.parse("2026-12-24T20:00:00Z")
private val DEC_27 = Instant.parse("2026-12-27T22:30:00Z")
private val JAN_2 = Instant.parse("2027-01-03T01:00:00Z")
private val JAN_3 = Instant.parse("2027-01-04T01:00:00Z")

/**
 * One event the way the calendar page marks it up. The end time and a 24-hour copy
 * follow the start, and a narrow no-break space comes before PM, which Java's `\s`
 * doesn't match.
 */
private fun calendarEvent(day: String, time: String) = """
    <article class="eventlist-event"><h1><a href="/calendar/song">An evening of song</a></h1><ul>
      <li><time class="event-date" datetime="2027-01-02">$day</time></li>
      <li><span><time>$time</time> <span></span> <time>11:00\u202fPM</time></span>
          <span><time>17:00</time><time>23:00</time></span></li>
    </ul></article>"""

private val CALENDAR_PAGE = "<html><script>var d = 'Friday, January 1, 2027 1:00 PM';</script>" +
    calendarEvent("Saturday, January 2, 2027", "5:00\u202fPM") +
    calendarEvent("Sunday, January 3, 2027", "5:00\u202fPM") +
    calendarEvent("Sunday, December 13, 2026", "5:00\u202fPM") + "</html>"

private const val HOME_PAGE = "<h3>Poems &amp; Pictures</h3><p><strong>Sunday, December 27th&nbsp;at 2:30 pm</strong></p>"

// runBlocking, not runTest: with virtual time the fetch timeout runs out before the
// mock engine, which answers on a real thread.
class UpcomingConcertsTest {

    private var nowMs = NOW.toEpochMilli()
    private val pages = mutableMapOf(CALENDAR to CALENDAR_PAGE, HOME to HOME_PAGE)
    /** Atomic, because the pages are asked for at the same time. */
    private val requests = AtomicInteger()

    private val source = HttpClient(
        MockEngine { request ->
            requests.incrementAndGet()
            pages[request.url.toString()]?.let { respond(it) } ?: respond("", HttpStatusCode.BadGateway)
        },
    )

    private fun upcoming(urls: List<String> = listOf(CALENDAR, HOME)) =
        UpcomingConcerts(source, urls, ttl = 1.hours, retryAfter = 5.minutes, clock = { nowMs })

    @Test
    fun datesFromEveryPageComeSoonestFirstWithoutThePastOnes() = runBlocking<Unit> {
        assertEquals(listOf(DEC_27, JAN_2, JAN_3), upcoming().dates())
    }

    @Test
    fun anEventOnBothPagesIsListedOnce() = runBlocking<Unit> {
        pages[HOME] = "<p>Saturday, January 2nd at 5 pm</p>"
        assertEquals(listOf(JAN_2, JAN_3), upcoming().dates())
    }

    @Test
    fun theWaysADateIsWritten() {
        listOf(
            "Sunday, December 27th at 2:30 pm",
            "Sunday, December 27, 2026 2:30 PM",
            "Sun, Dec 27 @ 2:30pm",
            "Sun. Dec. 27, 2:30 p.m.",
            "SUNDAY,<br>December 27<sup>th</sup> \n at 2:30 PM",
        ).forEach { assertEquals(listOf(DEC_27), UpcomingConcerts.parse(it, NOW), it) }
    }

    @Test
    fun noonAndMidnight() {
        assertEquals(
            listOf(Instant.parse("2026-12-27T20:00:00Z"), Instant.parse("2026-12-27T08:00:00Z")),
            UpcomingConcerts.parse("Sunday, December 27 at 12 pm, Sunday, December 27 at 12 am", NOW),
        )
    }

    @Test
    fun aDateWithoutAYearRollsIntoTheNext() {
        assertEquals(listOf(JAN_2), UpcomingConcerts.parse("Saturday, January 2nd at 5:00 pm", NOW))
    }

    @Test
    fun daylightSavingTimeIsAppliedInSummer() {
        assertEquals(
            listOf(Instant.parse("2027-06-06T00:00:00Z")),
            UpcomingConcerts.parse("Saturday, June 5, 2027 5:00 PM", NOW),
        )
    }

    /** Left on the page into the new year, December 27 must not turn into a date a year away. */
    @Test
    fun anAnnouncementLeftUpAfterItsDayIsNotReadAsNextYears() {
        assertEquals(
            emptyList(),
            UpcomingConcerts.parse("Sunday, December 27th at 2:30 pm", Instant.parse("2027-01-05T20:00:00Z")),
        )
    }

    @Test
    fun whatIsNotADateWithATimeIsSkipped() {
        listOf(
            "Sunday, December 27, 2026",
            "Sunday, December 32 at 2:30 pm",
            "Sunday, December 27 at 14:30 pm",
            "Sunday, December 27 at 2:75 pm",
            "Open Monday to Friday, 9 am",
        ).forEach { assertEquals(emptyList(), UpcomingConcerts.parse(it, NOW), it) }
    }

    /** A concert that starts late has not been missed yet, so whoever asks just then still hears of it. */
    @Test
    fun aDateIsKeptForHalfAnHourAfterItsTimeAndThenDroppedWithoutAskingAgain() = runBlocking<Unit> {
        nowMs = DEC_27.minusSeconds(60).toEpochMilli()
        val upcoming = upcoming()
        assertEquals(DEC_27, upcoming.dates()?.first())

        nowMs = DEC_27.toEpochMilli() + 29.minutes.inWholeMilliseconds
        assertEquals(DEC_27, upcoming.dates()?.first())

        nowMs = DEC_27.toEpochMilli() + 30.minutes.inWholeMilliseconds

        assertEquals(listOf(JAN_2, JAN_3), upcoming.dates())
        assertEquals(2, requests.get())
    }

    @Test
    fun aPageThatFailsKeepsItsDatesAndIsAskedAgainSooner() = runBlocking<Unit> {
        val upcoming = upcoming()
        upcoming.dates()
        pages.remove(HOME)
        nowMs += 1.hours.inWholeMilliseconds
        assertEquals(listOf(DEC_27, JAN_2, JAN_3), upcoming.dates())
        assertEquals(4, requests.get())

        nowMs += 1.minutes.inWholeMilliseconds
        upcoming.dates()
        assertEquals(4, requests.get(), "a failing page is not asked on every request")

        pages[HOME] = "<p>No announcement</p>"
        nowMs += 5.minutes.inWholeMilliseconds
        assertEquals(listOf(JAN_2, JAN_3), upcoming.dates())
    }

    @Test
    fun noReadablePageIsNoAnswer() = runBlocking<Unit> {
        pages.clear()
        assertNull(upcoming().dates())
    }

    @Test
    fun theRouteGivesTimesAndNothingAboutThePages() = testApplication {
        application { module(config, httpClient = source, upcomingConcerts = upcoming()) }

        val response = client.get(UPCOMING_CONCERTS_PATH)
        val body = response.bodyAsText()

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"dates":["$DEC_27","$JAN_2","$JAN_3"]}""", body)
        assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertFalse(body.contains("site.example"))
    }

    @Test
    fun anUnsetCalendarIsUnavailableAndAnUnreadableOneIsABadGateway() {
        testApplication {
            application { module(config, httpClient = source, upcomingConcerts = upcoming(urls = emptyList())) }
            assertEquals(HttpStatusCode.ServiceUnavailable, client.get(UPCOMING_CONCERTS_PATH).status)
        }
        pages.clear()
        testApplication {
            application { module(config, httpClient = source, upcomingConcerts = upcoming()) }
            assertEquals(HttpStatusCode.BadGateway, client.get(UPCOMING_CONCERTS_PATH).status)
        }
    }

    private val config = ServerConfig.fromEnvironment { name ->
        when (name) {
            "SONIOX_API_KEY" -> "k"
            "APOLLO_GUILD_ID" -> "g"
            else -> null
        }
    }
}
