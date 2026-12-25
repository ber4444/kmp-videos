package com.livingpresence.inner.circle.squared

import java.util.Calendar
import java.util.GregorianCalendar
import kotlin.time.Instant

internal actual fun Instant.toViewerTime(): ViewerTime {
    // Gregorian by name: in some locales the default is another calendar.
    val calendar = GregorianCalendar().apply { timeInMillis = toEpochMilliseconds() }
    return ViewerTime(
        month = calendar.get(Calendar.MONTH) + 1,
        day = calendar.get(Calendar.DAY_OF_MONTH),
        // Calendar counts from 1 for Sunday.
        dayOfWeek = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1,
        hour = calendar.get(Calendar.HOUR_OF_DAY),
        minute = calendar.get(Calendar.MINUTE),
    )
}
