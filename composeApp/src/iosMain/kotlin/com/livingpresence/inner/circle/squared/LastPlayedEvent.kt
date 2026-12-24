package com.livingpresence.inner.circle.squared

import platform.Foundation.NSUserDefaults

/**
 * The feed entry played last, so "play" in a car with nothing loaded resumes it. Android's
 * counterpart is `LastPlayedStore`. Only the number is kept, and whoever resumes it looks it
 * up in the current feed: a member's event can't come back after signing out.
 */
internal class LastPlayedEvent(private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    var eventNumber: Int?
        get() = if (defaults.objectForKey(KEY) == null) null else defaults.integerForKey(KEY).toInt()
        set(value) {
            if (value == null) defaults.removeObjectForKey(KEY) else defaults.setInteger(value.toLong(), KEY)
        }

    private companion object {
        const val KEY = "last_played_event"
    }
}
