package com.livingpresence.inner.circle.squared

import kotlin.time.Instant

@JsFun("(ms) => new Date(ms).getMonth()")
private external fun jsMonth(epochMs: Double): Int

@JsFun("(ms) => new Date(ms).getDate()")
private external fun jsDayOfMonth(epochMs: Double): Int

@JsFun("(ms) => new Date(ms).getDay()")
private external fun jsDayOfWeek(epochMs: Double): Int

@JsFun("(ms) => new Date(ms).getHours()")
private external fun jsHours(epochMs: Double): Int

@JsFun("(ms) => new Date(ms).getMinutes()")
private external fun jsMinutes(epochMs: Double): Int

internal actual fun Instant.toViewerTime(): ViewerTime {
    val ms = toEpochMilliseconds().toDouble()
    return ViewerTime(
        month = jsMonth(ms) + 1,
        day = jsDayOfMonth(ms),
        // JavaScript counts from 0 for Sunday.
        dayOfWeek = (jsDayOfWeek(ms) + 6) % 7 + 1,
        hour = jsHours(ms),
        minute = jsMinutes(ms),
    )
}
