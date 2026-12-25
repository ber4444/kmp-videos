package com.livingpresence.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.Month
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** When the next concerts are. Mirrored by `FeedConfig.upcomingConcertsUrl` in `composeApp`. */
const val UPCOMING_CONCERTS_PATH = "/v1/concerts/upcoming"

/**
 * How long a start time is still given after it has come. Without this, someone who
 * opens the Concerts page a minute into a late concert would be told only about the
 * one after it, and the page would not know to look for this one. Mirrored by the
 * constant of the same name in `composeApp`, which decides what the viewer is told.
 */
val CONCERT_LATE_ALLOWANCE: Duration = 30.minutes

/**
 * Start times as ISO-8601 instants, soonest first: those still to come, and one that
 * came less than [CONCERT_LATE_ALLOWANCE] ago, whose concert may not be up yet.
 */
@Serializable
data class UpcomingConcertDates(val dates: List<String>)

/**
 * When the next concerts start, read from the public web pages at
 * `CONCERT_CALENDAR_URLS`.
 *
 * The app shows these times and nothing else about the pages, so the answer holds
 * no title and no link, and the addresses stay in this service's environment.
 *
 * **It reads the pages' text, not their markup.** Not every event is in the
 * calendar: one may be announced only as a line on another page ("Sunday,
 * December 27th at 2:30 pm"). The calendar prints its dates the same way, so one
 * pattern reads both and survives a change of layout. Calendars often offer JSON
 * and iCal versions too, but the site's `robots.txt` may ask programs to stay off
 * those, so check it before pointing this at one.
 *
 * A page that can't be read keeps the dates it last gave, and is asked again after
 * [retryAfter] rather than [ttl]. A date is left out [CONCERT_LATE_ALLOWANCE] after it
 * has come, however old the copy it came from.
 */
class UpcomingConcerts(
    private val httpClient: HttpClient,
    private val calendarUrls: List<String>,
    private val ttl: Duration = 1.hours,
    private val retryAfter: Duration = 5.minutes,
    private val fetchTimeout: Duration = 10.seconds,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(UpcomingConcerts::class.java)
    private val mutex = Mutex()
    private val lastRead = mutableMapOf<String, List<Instant>>()
    private var readAgainAtMs = Long.MIN_VALUE

    val isConfigured: Boolean get() = calendarUrls.isNotEmpty()

    /** The start times as [UpcomingConcertDates] gives them, or null when no page has ever been readable. */
    suspend fun dates(): List<Instant>? = mutex.withLock {
        if (clock() >= readAgainAtMs) readPages()
        if (lastRead.isEmpty()) return null
        val oldest = Instant.ofEpochMilli(clock() - CONCERT_LATE_ALLOWANCE.inWholeMilliseconds)
        lastRead.values.flatten().filter { it > oldest }.distinct().sorted()
    }

    private suspend fun readPages() {
        val pages = coroutineScope {
            calendarUrls.map { url -> async { url to read(url) } }.awaitAll()
        }
        pages.forEachIndexed { index, (url, dates) ->
            if (dates != null) lastRead[url] = dates
            // A calendar that suddenly has no dates at all, past ones included, has
            // probably changed how it writes them, and the app would only go quiet.
            logger.info("Concert calendar page ${index + 1}: ${dates?.let { "${it.size} dates" } ?: "unreadable"}")
        }
        val wait = if (pages.all { it.second != null }) ttl else retryAfter
        readAgainAtMs = clock() + wait.inWholeMilliseconds
    }

    private suspend fun read(url: String): List<Instant>? = withTimeoutOrNull(fetchTimeout) {
        runCatching {
            val response = httpClient.get(url)
            if (response.status.isSuccess()) parse(response.bodyAsText(), Instant.ofEpochMilli(clock())) else null
        }.getOrNull()
    }

    companion object {
        /** The pages give local times without naming a zone. Every concert is in California. */
        private val ZONE = ZoneId.of("America/Los_Angeles")

        private val INVISIBLE = Regex(
            """<(script|style)\b.*?</\1\s*>|<!--.*?-->""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val TAG = Regex("""<[^>]*>""")
        /** `\p{Z}` for the no-break spaces, which `\s` leaves out: the calendar has one before "PM". */
        private val SPACES = Regex("""(?:[\s\p{Z}]|&nbsp;|&#160;|&#8239;)+""")

        /**
         * "Saturday, January 2, 2027 5:00 PM", "Sunday, December 27th at 2:30 pm".
         * A date with no time is no match: there would be nothing to tell the viewer.
         */
        private val DATE = Regex(
            """\b(Mon|Tue|Wed|Thu|Fri|Sat|Sun)[a-z]*\.? ?,? """ +
                """(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.? """ +
                """(\d{1,2})(?: ?(?:st|nd|rd|th))?\b(?: ?,? (\d{4})\b)? ?,?(?: at| @| -| –)? """ +
                """(\d{1,2})(?::(\d{2}))? ?([ap])\.?m\b""",
            RegexOption.IGNORE_CASE,
        )

        /** Every date with a time in [html], past ones included. [now] settles a date without a year. */
        fun parse(html: String, now: Instant): List<Instant> {
            val text = html.replace(INVISIBLE, " ").replace(TAG, " ").replace(SPACES, " ")
            return DATE.findAll(text).mapNotNull { startOf(it, now) }.distinct().toList()
        }

        private fun startOf(match: MatchResult, now: Instant): Instant? {
            val (weekday, month, day, year, hour, minute, half) = match.destructured
            val weekdayNumber = DayOfWeek.entries.first { it.name.startsWith(weekday, ignoreCase = true) }
            val monthNumber = Month.entries.first { it.name.startsWith(month, ignoreCase = true) }
            fun dateIn(year: Int) = runCatching { LocalDate.of(year, monthNumber, day.toInt()) }.getOrNull()

            // Without a year, the weekday tells this year from the next. It also rules
            // out an announcement left on the page after its day: next year the same
            // date falls on another weekday.
            val thisYear = now.atZone(ZONE).year
            val date = year.toIntOrNull()?.let(::dateIn)
                ?: listOf(thisYear, thisYear + 1).mapNotNull(::dateIn).firstOrNull { it.dayOfWeek == weekdayNumber }
                ?: return null

            if (hour.toInt() !in 1..12) return null
            val hourOfDay = hour.toInt() % 12 + if (half.equals("p", ignoreCase = true)) 12 else 0
            val time = runCatching { LocalTime.of(hourOfDay, minute.ifEmpty { "0" }.toInt()) }.getOrNull() ?: return null
            return date.atTime(time).atZone(ZONE).toInstant()
        }
    }
}

/** Answers [UPCOMING_CONCERTS_PATH]. */
internal suspend fun ApplicationCall.respondUpcomingConcerts(concerts: UpcomingConcerts) {
    allowAnyOrigin()
    if (!concerts.isConfigured) {
        respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("Concert dates are not available right now."))
        return
    }
    val dates = concerts.dates() ?: run {
        respond(HttpStatusCode.BadGateway, ErrorResponse("Could not load the concert dates right now."))
        return
    }
    response.header(HttpHeaders.CacheControl, "no-cache")
    respond(UpcomingConcertDates(dates.map { it.toString() }))
}
