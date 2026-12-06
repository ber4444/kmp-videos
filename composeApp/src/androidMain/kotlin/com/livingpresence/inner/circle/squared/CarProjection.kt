package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.car.app.connection.CarConnection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the phone is projecting to a car through Android Auto, for the whole process.
 *
 * While it is, the app plays audio only, whoever starts playback:
 * - A video playing when the phone connects goes to the car's audio-only rendition at the
 *   same position, as if the car had picked it ([CarLibraryCallback.onCarConnected]).
 * - A video opened on the phone while connected plays as audio the same way
 *   ([CarLibraryCallback.onAddMediaItems]).
 * - Captions stay off, the player screen doesn't take its video back, and it doesn't
 *   shrink into PiP ([BackgroundAudioPolicy]).
 *
 * Video comes back once the car disconnects and the player screen is seen.
 *
 * Android Auto publishes its state through a content provider that [CarConnection] reads.
 * It reports projection for any app, so it fits a media app with no car-app screens.
 */
internal object CarProjection {
    private val state = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = state.asStateFlow()
    private var watching = false

    /** Starts following Android Auto's state, once per process. Main thread only. */
    fun watch(context: Context) {
        if (watching) return
        watching = true
        CarConnection(context.applicationContext).type.observeForever { type ->
            state.value = type == CarConnection.CONNECTION_TYPE_PROJECTION
        }
    }
}
