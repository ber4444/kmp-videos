package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The feed the gallery last loaded, for surfaces that have no gallery of their own.
 *
 * Android Auto browses the app through the playback service, which has no
 * [MainViewModel] and must not load a feed of its own: [VideoRepository] writes the
 * process-wide stream host as it loads, and a second loader would overwrite the
 * signed-in account's host with the public one. Listing what the gallery last showed
 * also means the car's list follows who is signed in: on Android the playback service
 * watches [events] and tells a connected car to reload. [MainViewModel.clearFeed] empties
 * it on sign-out, so a car never lists a feed the phone has already dropped.
 */
internal object PublishedFeed {

    private val state = MutableStateFlow<List<EventInfo>>(emptyList())

    val events: StateFlow<List<EventInfo>> = state.asStateFlow()

    fun publish(events: List<EventInfo>) {
        state.value = events
    }

    fun clear() {
        state.value = emptyList()
    }

    /** The feed entry the player was opened for, matched on the URL it was handed. */
    fun findByStreamUrl(streamUrl: String): EventInfo? =
        state.value.firstOrNull { it.streamUrl == streamUrl }
}
