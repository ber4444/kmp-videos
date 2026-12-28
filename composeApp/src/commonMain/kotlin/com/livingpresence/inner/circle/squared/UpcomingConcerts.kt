package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * What `:server` answers at [FeedConfig.upcomingConcertsUrl]: ISO-8601 instants, soonest
 * first. The first may be up to [CONCERT_LATE_ALLOWANCE] old.
 */
@Serializable
internal data class UpcomingConcertDates(val dates: List<String> = emptyList()) {
    /** The dates as instants. One that doesn't parse is left out rather than costing the rest. */
    fun instants(): List<Instant> = dates.mapNotNull(Instant::parseOrNull)
}

/** The dates `:server` gives, or null when they could not be read. For the gallery and the car alike. */
internal suspend fun HttpClient.loadUpcomingConcerts(
    json: Json = Json { ignoreUnknownKeys = true },
): List<Instant>? = runCatching {
    val response = get(FeedConfig.upcomingConcertsUrl)
    if (response.status.isSuccess()) {
        json.decodeFromString<UpcomingConcertDates>(response.bodyAsText()).instants()
    } else {
        null
    }
}.getOrNull()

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
 * Whether one of [dates] is about now, so its concert may turn up in the list at any moment.
 *
 * A stream usually opens a little before its concert, and a concert may start late.
 */
internal fun isConcertDue(dates: List<Instant>, now: Instant): Boolean =
    dates.any { now >= it - CONCERT_EARLY_ALLOWANCE && now < it + CONCERT_LATE_ALLOWANCE }

/**
 * The note for [dates], or null when it has nothing to tell.
 *
 * It gives times only, in the viewer's own time zone. Where the dates come from is
 * the server's business, and the note must not name it.
 *
 * @param isLive A concert is live in the list. The date that is due is then that
 *   concert's, so the note is about the ones after it. Until then a date whose time has
 *   come stays: skipping ahead would say there is no concert just as it begins.
 */
internal fun upcomingNote(
    dates: List<Instant>,
    now: Instant,
    isLive: Boolean,
    viewerTime: (Instant) -> ViewerTime = Instant::toViewerTime,
): UpcomingNote? {
    val oldest = if (isLive) now + CONCERT_EARLY_ALLOWANCE else now - CONCERT_LATE_ALLOWANCE
    val upcoming = dates.filter { it > oldest }.sorted().take(MAX_DATES)
    val next = upcoming.firstOrNull() ?: return null
    return UpcomingNote(
        next = if (next > now) "Next video available ${viewerTime(next).spelledOut()}" else STARTING_NOW,
        later = upcoming.drop(1).takeIf { it.isNotEmpty() }
            ?.joinToString(separator = " and ", prefix = "Then ") { viewerTime(it).spelledOut() },
    )
}

/** [upcomingNote] for the time it is now, which moves on as the dates come and go. */
@Composable
internal fun rememberUpcomingNote(dates: List<Instant>, isLive: Boolean): UpcomingNote? {
    var now by remember(dates) { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(dates) {
        // Looks once a minute instead of sleeping until the date: a delay stands still
        // while an Android device sleeps, so a long one would end hours late.
        while (dates.any { it + CONCERT_LATE_ALLOWANCE > now }) {
            delay(1.minutes)
            now = Clock.System.now()
        }
    }
    return remember(dates, now, isLive) { upcomingNote(dates, now, isLive) }
}

/**
 * Calls [look] once a minute while a concert is due and none is live, so that whoever
 * waits on the Concerts page gets it without knowing to refresh.
 *
 * Only while the page is on screen, and at once when it comes back to it. The player
 * replaces the page, so this never downloads anything next to a video.
 */
@Composable
internal fun LookForDueConcert(
    dates: List<Instant>,
    isLive: Boolean,
    clock: Clock = Clock.System,
    look: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentLook by rememberUpdatedState(look)
    LaunchedEffect(dates, isLive, lifecycle) {
        if (isLive) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(onScreenLifecycleState) {
            while (dates.any { it + CONCERT_LATE_ALLOWANCE > clock.now() }) {
                if (isConcertDue(dates, clock.now())) currentLook()
                delay(1.minutes)
            }
        }
    }
}

/** "Sunday, December 27 at 2:30 PM" */
private fun ViewerTime.spelledOut(): String {
    val hourOnClock = if (hour % 12 == 0) 12 else hour % 12
    val half = if (hour < 12) "AM" else "PM"
    return "${WEEKDAYS[dayOfWeek - 1]}, ${MONTHS[month - 1]} $day at " +
        "$hourOnClock:${minute.toString().padStart(2, '0')} $half"
}

private const val STARTING_NOW = "Next video starting any moment now"

/** How long before its start a concert is looked for. */
internal val CONCERT_EARLY_ALLOWANCE = 10.minutes

/**
 * How long after its start a concert that has not turned up is still expected. Mirrors
 * `:server`, which goes on giving a date this long.
 */
internal val CONCERT_LATE_ALLOWANCE = 30.minutes

/** The next date and the two after it. A whole season would push the videos off a phone's screen. */
private const val MAX_DATES = 3

private val WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private val MONTHS = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)
