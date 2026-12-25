package com.livingpresence.inner.circle.squared

import org.junit.After
import org.junit.Test
import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.time.Instant

/** Android's side of [toViewerTime], in zones that put the same instant on different days. */
class ViewerTimeTest {

    private val zoneBefore = TimeZone.getDefault()
    private val localeBefore = Locale.getDefault()
    private val concert = Instant.parse("2026-12-27T22:30:00Z")

    @After
    fun restoreDefaults() {
        TimeZone.setDefault(zoneBefore)
        Locale.setDefault(localeBefore)
    }

    @Test
    fun theTimeIsTheViewersOwn() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        assertEquals(ViewerTime(month = 12, day = 27, dayOfWeek = 7, hour = 14, minute = 30), concert.toViewerTime())

        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Budapest"))
        assertEquals(ViewerTime(month = 12, day = 27, dayOfWeek = 7, hour = 23, minute = 30), concert.toViewerTime())

        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        assertEquals(ViewerTime(month = 12, day = 28, dayOfWeek = 1, hour = 7, minute = 30), concert.toViewerTime())
    }

    @Test
    fun aLocaleWithAnotherCalendarChangesNothing() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        Locale.setDefault(Locale.forLanguageTag("ja-JP-u-ca-japanese"))
        assertEquals(ViewerTime(month = 12, day = 27, dayOfWeek = 7, hour = 14, minute = 30), concert.toViewerTime())
    }
}
