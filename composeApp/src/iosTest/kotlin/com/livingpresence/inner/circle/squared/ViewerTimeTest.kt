package com.livingpresence.inner.circle.squared

import platform.Foundation.NSTimeZone
import platform.Foundation.defaultTimeZone
import platform.Foundation.setDefaultTimeZone
import platform.Foundation.timeZoneWithName
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** iOS's side of [toViewerTime], in zones that put the same instant on different days. */
class ViewerTimeTest {

    private val zoneBefore = NSTimeZone.defaultTimeZone
    private val concert = Instant.parse("2026-12-27T22:30:00Z")

    @AfterTest
    fun restoreZone() {
        NSTimeZone.setDefaultTimeZone(zoneBefore)
    }

    private fun inZone(name: String): ViewerTime {
        NSTimeZone.setDefaultTimeZone(NSTimeZone.timeZoneWithName(name)!!)
        return concert.toViewerTime()
    }

    @Test
    fun theTimeIsTheViewersOwn() {
        assertEquals(ViewerTime(month = 12, day = 27, dayOfWeek = 7, hour = 14, minute = 30), inZone("America/Los_Angeles"))
        assertEquals(ViewerTime(month = 12, day = 28, dayOfWeek = 1, hour = 7, minute = 30), inZone("Asia/Tokyo"))
    }
}
