package com.livingpresence.inner.circle.squared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** One row of the car's list. [durationMs] is 0 for a live event, or if it isn't known. */
public class CarFeedRow internal constructor(
    public val eventNumber: Int,
    public val title: String,
    public val isLive: Boolean,
    public val durationMs: Long,
)

/** What plays now. [eventNumber] is -1 for a stream that is in no feed, and [durationMs] 0 for a live one. */
public class CarNowPlaying internal constructor(
    public val eventNumber: Int,
    public val title: String,
    public val isPlaying: Boolean,
    public val isLive: Boolean,
    public val positionMs: Long,
    public val durationMs: Long,
)

/** Ends what [CarPlayBridge] started when it handed this out. */
public class CarObservation internal constructor(private val job: Job) {
    public fun cancel() {
        job.cancel()
    }
}

/**
 * The app as CarPlay's scene delegate sees it, which is Swift because its templates are
 * UIKit. Nothing calls it yet: the scene needs Apple's CarPlay entitlement. See
 * `docs/carplay-plan.md`.
 *
 * Call it on the main thread, where it also calls back. The rules are in [CarFeed] and
 * [CarCatalog], and playback is [IosPlaybackEngine]'s.
 */
public object CarPlayBridge {
    private val scope: CoroutineScope = MainScope()
    private val feed: CarFeed by lazy {
        val lastPlayed = LastPlayedEvent()
        CarFeed(
            catalog = CarCatalog(createHttpClient()),
            lastPlayed = { lastPlayed.eventNumber },
            play = IosPlaybackEngine::play,
        )
    }

    /** Lists what the phone's gallery shows, or else the public concerts. [onError] gets a text to show. */
    public fun loadFeed(onResult: (List<CarFeedRow>) -> Unit, onError: (String) -> Unit) {
        scope.launch {
            val events = try {
                feed.events()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("carplay: the feed did not load: ${e.message}")
                emptyList()
            }
            if (events.isEmpty()) {
                onError(CAR_NOTHING_TO_LIST_MESSAGE)
            } else {
                onResult(events.map { CarFeedRow(it.eventNumber, it.title, it.isLive, it.durationMs) })
            }
        }
    }

    /** Calls [onChange] whenever the phone's gallery shows something else, as after signing out. */
    public fun observeFeed(onChange: () -> Unit): CarObservation = CarObservation(
        scope.launch { PublishedFeed.events.drop(1).collect { onChange() } },
    )

    /** Plays a row. Without [wantVideo], only its sound is downloaded. */
    public fun play(eventNumber: Int, wantVideo: Boolean) {
        scope.launch {
            if (!feed.play(eventNumber, wantVideo)) println("carplay: event $eventNumber is not in the feed")
        }
    }

    /** For "play" with nothing loaded: plays what was played last, if the feed still has it. */
    public fun resumeLast(wantVideo: Boolean) {
        scope.launch {
            if (!feed.resume(wantVideo)) println("carplay: nothing to resume")
        }
    }

    /** Calls [onChange] now and at every change, with null while nothing is loaded. */
    public fun observe(onChange: (CarNowPlaying?) -> Unit): CarObservation = CarObservation(
        scope.launch { IosPlaybackEngine.state.collect { onChange(it.toCarNowPlaying()) } },
    )
}

internal fun EngineState.toCarNowPlaying(): CarNowPlaying? = item?.let {
    CarNowPlaying(
        eventNumber = it.eventNumber ?: -1,
        title = it.title,
        isPlaying = isPlaying,
        isLive = isLive,
        positionMs = positionMs,
        durationMs = durationMs,
    )
}
