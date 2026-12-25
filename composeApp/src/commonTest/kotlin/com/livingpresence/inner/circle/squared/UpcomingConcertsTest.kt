package com.livingpresence.inner.circle.squared

import com.livingpresence.inner.circle.squared.transcription.TranscriptionSecrets
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val NOW = Instant.parse("2026-12-24T20:00:00Z")
private val DEC_27 = Instant.parse("2026-12-27T22:30:00Z")
private val JAN_2 = Instant.parse("2027-01-03T01:00:00Z")
private val JAN_3 = Instant.parse("2027-01-04T01:00:00Z")

class UpcomingConcertsTest {

    private val california = mapOf(
        DEC_27 to ViewerTime(month = 12, day = 27, dayOfWeek = 7, hour = 14, minute = 30),
        JAN_2 to ViewerTime(month = 1, day = 2, dayOfWeek = 6, hour = 17, minute = 0),
        JAN_3 to ViewerTime(month = 1, day = 3, dayOfWeek = 7, hour = 17, minute = 5),
    )

    private fun note(vararg dates: Instant, now: Instant = NOW, isLive: Boolean = false) =
        upcomingNote(dates.toList(), now, isLive, california::getValue)

    private val endpointBefore = TranscriptionSecrets.sonioxTokenEndpoint

    @AfterTest
    fun restoreEndpoint() {
        TranscriptionSecrets.sonioxTokenEndpoint = endpointBefore
    }

    @Test
    fun theNextDateLeadsAndTheOnesAfterItFollow() {
        assertEquals(
            UpcomingNote(
                next = "Next video available Sunday, December 27 at 2:30 PM",
                later = "Then Saturday, January 2 at 5:00 PM and Sunday, January 3 at 5:05 PM",
            ),
            note(JAN_2, JAN_3, DEC_27),
        )
    }

    @Test
    fun aSingleDateHasNothingAfterIt() {
        assertEquals(UpcomingNote("Next video available Sunday, December 27 at 2:30 PM", later = null), note(DEC_27))
    }

    /** Skipping ahead to January would say there is no concert just as it begins. */
    @Test
    fun aConcertWhoseTimeHasComeIsStartingUntilItIsLive() {
        val starting = UpcomingNote(
            next = "Next video starting any moment now",
            later = "Then Saturday, January 2 at 5:00 PM",
        )
        assertEquals(starting, note(DEC_27, JAN_2, now = DEC_27))
        assertEquals(starting, note(DEC_27, JAN_2, now = DEC_27 + 29.minutes))
        assertEquals(starting.copy(later = null), note(DEC_27, now = DEC_27))

        assertEquals(
            UpcomingNote("Next video available Saturday, January 2 at 5:00 PM", later = null),
            note(DEC_27, JAN_2, now = DEC_27, isLive = true),
        )
    }

    @Test
    fun aConcertThatNeverCameIsGivenUpAfterHalfAnHour() {
        val now = DEC_27 + 30.minutes
        assertEquals("Next video available Saturday, January 2 at 5:00 PM", note(DEC_27, JAN_2, now = now)?.next)
        assertNull(note(DEC_27, now = now))
        assertNull(note())
    }

    /** The stream opens ahead of time: what is live is that concert, not something before it. */
    @Test
    fun aConcertThatIsLiveEarlyIsNoLongerTheNextOne() {
        val now = DEC_27 - 5.minutes
        assertEquals("Next video available Sunday, December 27 at 2:30 PM", note(DEC_27, JAN_2, now = now)?.next)
        assertEquals(
            "Next video available Saturday, January 2 at 5:00 PM",
            note(DEC_27, JAN_2, now = now, isLive = true)?.next,
        )
    }

    @Test
    fun aConcertIsDueFromTenMinutesBeforeItsTimeToHalfAnHourAfter() {
        val dates = listOf(DEC_27, JAN_2)
        listOf(DEC_27 - 10.minutes, DEC_27, DEC_27 + 29.minutes, JAN_2).forEach { assertTrue(isConcertDue(dates, it), "$it") }
        listOf(NOW, DEC_27 - 11.minutes, DEC_27 + 30.minutes, JAN_3).forEach { assertFalse(isConcertDue(dates, it), "$it") }
    }

    @Test
    fun onlyThreeDatesAreNamed() {
        val season = List(10) { DEC_27 + it.days }
        val asked = mutableListOf<Instant>()

        upcomingNote(season, NOW, isLive = false) { asked += it; california.getValue(DEC_27) }

        assertEquals(season.take(3), asked)
    }

    @Test
    fun midnightAndNoonReadAsTwelve() {
        fun at(hour: Int) = upcomingNote(listOf(DEC_27), NOW, isLive = false) { ViewerTime(12, 27, 7, hour, 0) }?.next
        assertEquals("Next video available Sunday, December 27 at 12:00 AM", at(0))
        assertEquals("Next video available Sunday, December 27 at 12:00 PM", at(12))
        assertEquals("Next video available Sunday, December 27 at 11:00 PM", at(23))
    }

    /** Runs against each platform's own calendar, in whatever zone the machine is in. */
    @Test
    fun thePlatformsCalendarMovesOnWithTheInstant() {
        val start = DEC_27.toViewerTime()

        assertEquals(start.copy(minute = start.minute + 1), (DEC_27 + 1.minutes).toViewerTime())
        val nextDay = (DEC_27 + 1.days).toViewerTime()
        assertEquals(start.hour to start.minute, nextDay.hour to nextDay.minute)
        assertEquals(start.day % 31 + 1, nextDay.day)
        assertEquals(start.dayOfWeek % 7 + 1, nextDay.dayOfWeek)
        // Two days either side of a time zone's reach, so the month is the same everywhere.
        assertEquals(12, Instant.parse("2026-12-15T12:00:00Z").toViewerTime().month)
        assertEquals(2, Instant.parse("2026-12-15T12:00:00Z").toViewerTime().dayOfWeek)
    }

    @Test
    fun theDatesComeFromTheTokenService() = runTest {
        TranscriptionSecrets.sonioxTokenEndpoint = "https://tokens.example/"
        val asked = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                asked += request.url.toString()
                respond("""{"dates":["$DEC_27","soon","$JAN_2"],"added_later":1}""")
            },
        )

        assertEquals(listOf(DEC_27, JAN_2), VideoRepository(client).loadUpcomingConcerts())
        assertEquals(listOf("https://tokens.example/v1/concerts/upcoming"), asked)
    }

    @Test
    fun noAnswerIsNoDatesRatherThanAnError() = runTest {
        TranscriptionSecrets.sonioxTokenEndpoint = "https://tokens.example"
        val refused = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val nonsense = HttpClient(MockEngine { respond("<html>") })
        val offline = HttpClient(MockEngine { error("offline") })

        listOf(refused, nonsense, offline).forEach { assertNull(VideoRepository(it).loadUpcomingConcerts()) }
    }
}
