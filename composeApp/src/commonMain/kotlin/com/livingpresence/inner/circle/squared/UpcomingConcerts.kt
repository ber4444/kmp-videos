package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** What `:server` answers at [FeedConfig.upcomingConcertsUrl]: ISO-8601 instants, soonest first. */
@Serializable
internal data class UpcomingConcertDates(val dates: List<String> = emptyList()) {
    /** The dates as instants. One that doesn't parse is left out rather than costing the rest. */
    fun instants(): List<Instant> = dates.mapNotNull(Instant::parseOrNull)
}

/** Clock and calendar where the viewer is. [month] counts from 1, and [dayOfWeek] from 1 for Monday. */
internal data class ViewerTime(val month: Int, val day: Int, val dayOfWeek: Int, val hour: Int, val minute: Int)

/**
 * This instant in the device's time zone. Each platform asks its own calendar:
 * kotlinx-datetime needs `java.time`, which Android has only from API 26, and the
 * app runs from 24 without desugaring.
 */
internal expect fun Instant.toViewerTime(): ViewerTime

/** The Concerts gallery's note on when there will be more to watch. */
internal data class UpcomingNote(val next: String, val later: String?)

/**
 * The note for [dates], or null when none of them is after [now].
 *
 * It gives times only, in the viewer's own time zone. Where the dates come from is
 * the server's business, and the note must not name it.
 */
internal fun upcomingNote(
    dates: List<Instant>,
    now: Instant,
    viewerTime: (Instant) -> ViewerTime = Instant::toViewerTime,
): UpcomingNote? {
    val upcoming = dates.filter { it > now }.sorted().take(MAX_DATES).map { viewerTime(it).spelledOut() }
    if (upcoming.isEmpty()) return null
    return UpcomingNote(
        next = "Next video available ${upcoming.first()}",
        later = upcoming.drop(1).takeIf { it.isNotEmpty() }?.joinToString(separator = " and ", prefix = "Then "),
    )
}

/** [upcomingNote] for the time it is now, which moves on to the next date once one has passed. */
@Composable
internal fun rememberUpcomingNote(dates: List<Instant>): UpcomingNote? {
    var now by remember(dates) { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(dates) {
        // Looks once a minute instead of sleeping until the date: a delay stands still
        // while an Android device sleeps, so a long one would end hours late.
        while (dates.any { it > now }) {
            delay(1.minutes)
            now = Clock.System.now()
        }
    }
    return remember(dates, now) { upcomingNote(dates, now) }
}

/** "Sunday, December 27 at 2:30 PM" */
private fun ViewerTime.spelledOut(): String {
    val hourOnClock = if (hour % 12 == 0) 12 else hour % 12
    val half = if (hour < 12) "AM" else "PM"
    return "${WEEKDAYS[dayOfWeek - 1]}, ${MONTHS[month - 1]} $day at " +
        "$hourOnClock:${minute.toString().padStart(2, '0')} $half"
}

/** The next date and the two after it. A whole season would push the videos off a phone's screen. */
private const val MAX_DATES = 3

private val WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private val MONTHS = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)
