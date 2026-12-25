package com.livingpresence.inner.circle.squared

import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMinute
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitWeekday
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSince1970
import kotlin.time.Instant

internal actual fun Instant.toViewerTime(): ViewerTime {
    // Gregorian by name: the device's own calendar may be another one, whose months
    // the note's English names don't fit.
    val calendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian!!)
    val parts = calendar.components(
        NSCalendarUnitMonth or NSCalendarUnitDay or NSCalendarUnitWeekday or
            NSCalendarUnitHour or NSCalendarUnitMinute,
        fromDate = NSDate.dateWithTimeIntervalSince1970(toEpochMilliseconds() / 1_000.0),
    )
    return ViewerTime(
        month = parts.month.toInt(),
        day = parts.day.toInt(),
        // NSCalendar counts from 1 for Sunday.
        dayOfWeek = (parts.weekday.toInt() + 5) % 7 + 1,
        hour = parts.hour.toInt(),
        minute = parts.minute.toInt(),
    )
}
