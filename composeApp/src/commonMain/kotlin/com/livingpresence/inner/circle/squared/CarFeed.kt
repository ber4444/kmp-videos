package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo

/**
 * What CarPlay asks of the app: the list, and playing a row of it. Every answer is looked up
 * in [CarCatalog]'s current list, so the car can neither show nor play a member's event once
 * the phone has signed out, not even the one it played last.
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target.
 */
internal class CarFeed(
    private val catalog: CarCatalog,
    private val lastPlayed: () -> Int?,
    private val play: (item: EngineItem, wantVideo: Boolean) -> Unit,
) {
    suspend fun events(): List<EventInfo> = catalog.events()

    /** Plays the row with [eventNumber]. False if the list has no such row any more. */
    suspend fun play(eventNumber: Int, wantVideo: Boolean): Boolean {
        val event = catalog.find(eventNumber) ?: return false
        play(EngineItem(event.streamUrl, event.title, event.eventNumber, event.recordingMs), wantVideo)
        return true
    }

    /** Plays what was played last, for "play" with nothing loaded. False if there is nothing. */
    suspend fun resume(wantVideo: Boolean): Boolean {
        val eventNumber = lastPlayed() ?: return false
        return play(eventNumber, wantVideo)
    }
}
