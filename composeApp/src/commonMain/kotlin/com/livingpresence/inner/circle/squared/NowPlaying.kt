package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import kotlin.math.abs

/** The app's name as the system's players show it: the artist line, and the car's browse root. */
internal const val APP_DISPLAY_NAME: String = "Apollo Videos"

/** What to call the stream at [url] when the feed has no title for it. */
internal fun titleFor(url: String): String {
    val eventNumber = parseEventNumber(url)
    return if (eventNumber != null) "Event $eventNumber" else APP_DISPLAY_NAME
}

/**
 * What the iOS playback engine was asked to play. [eventNumber] is the feed entry's, if it
 * is one, and [recordingMs] says which recording that is ([EventInfo.recordingMs]).
 */
internal data class EngineItem(
    val url: String,
    val title: String,
    val eventNumber: Int?,
    val recordingMs: Long? = null,
)

/**
 * What the iOS playback engine is doing, for whatever shows it outside the player screen:
 * the lock screen, Control Center and CarPlay.
 *
 * @property item null when nothing is loaded; the rest means nothing then.
 * @property isPlaying the viewer hasn't paused. It stays true through a stall and while a
 * lost connection is being recovered.
 * @property isWaiting it should be playing, but nothing moves for lack of data.
 * @property durationMs 0 until known, and always for a live stream.
 * @property hasStopped it couldn't load the stream and has stopped trying, until Play.
 */
internal data class EngineState(
    val item: EngineItem? = null,
    val isPlaying: Boolean = false,
    val isWaiting: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val isLive: Boolean = false,
    val hasStopped: Boolean = false,
) {
    /**
     * Whether the viewer may move about in it. AVPlayer gives a live stream no duration, so
     * there is no scale to seek on, and the player screen shows no slider either.
     */
    val isSeekable: Boolean get() = item != null && !isLive && durationMs > 0
}

/** The entry for the system's Now Playing display. Null fields are left out of it. */
internal data class NowPlayingEntry(
    val title: String,
    val isLive: Boolean,
    val durationMs: Long?,
    val elapsedMs: Long?,
    val rate: Double,
)

/** What the system should show for this state, or null for nothing. */
internal fun EngineState.nowPlaying(): NowPlayingEntry? = item?.let {
    NowPlayingEntry(
        title = it.title,
        isLive = isLive,
        durationMs = durationMs.takeIf { isSeekable },
        elapsedMs = positionMs.takeIf { isSeekable },
        // The system runs its own clock from the rate, which must stand still in a stall.
        rate = if (isPlaying && !isWaiting) 1.0 else 0.0,
    )
}

/**
 * Whether [next] has to be published, [sinceMs] after this was. The engine reports a new
 * position four times a second. The system counts on from the last one by itself, so only
 * a position it wouldn't have arrived at is news.
 */
internal fun NowPlayingEntry?.isOutdatedBy(next: NowPlayingEntry?, sinceMs: Long): Boolean {
    if (this == null || next == null) return this != next
    if (copy(elapsedMs = null) != next.copy(elapsedMs = null)) return true
    if (elapsedMs == null || next.elapsedMs == null) return elapsedMs != next.elapsedMs
    return abs(next.elapsedMs - (elapsedMs + rate * sinceMs)) > NOW_PLAYING_DRIFT_MS
}

private const val NOW_PLAYING_DRIFT_MS = 1_000

/** The buttons outside the app that the engine answers to: lock screen, headset, car. */
internal enum class RemoteCommand { PLAY, PAUSE, TOGGLE, SKIP_FORWARD, SKIP_BACKWARD, SEEK }

/** How far one press of a remote skip button goes. */
internal const val REMOTE_SKIP_SECONDS: Int = 15

/** The commands that make sense in this state; the system hides or greys out the others. */
internal fun EngineState.enabledCommands(): Set<RemoteCommand> = when {
    item == null -> emptySet()
    isSeekable -> RemoteCommand.entries.toSet()
    else -> setOf(RemoteCommand.PLAY, RemoteCommand.PAUSE, RemoteCommand.TOGGLE)
}

/** What a remote command can do to the player. The player screen's own buttons do the same. */
internal interface PlayerTransport {
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
}

/**
 * Carries out [command] on a player in this state. [positionMs] is the target of a
 * [RemoteCommand.SEEK]. False if the command isn't available, which the system is told.
 */
internal fun EngineState.perform(
    command: RemoteCommand,
    transport: PlayerTransport,
    positionMs: Long? = null,
): Boolean {
    if (command !in enabledCommands()) return false
    when (command) {
        RemoteCommand.PLAY -> transport.play()
        RemoteCommand.PAUSE -> transport.pause()
        RemoteCommand.TOGGLE -> if (isPlaying) transport.pause() else transport.play()
        RemoteCommand.SKIP_FORWARD -> transport.seekTo(within(this.positionMs + REMOTE_SKIP_SECONDS * 1_000L))
        RemoteCommand.SKIP_BACKWARD -> transport.seekTo(within(this.positionMs - REMOTE_SKIP_SECONDS * 1_000L))
        RemoteCommand.SEEK -> transport.seekTo(within(positionMs ?: return false))
    }
    return true
}

private fun EngineState.within(positionMs: Long): Long = positionMs.coerceIn(0L, durationMs)
