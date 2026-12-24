@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.livingpresence.inner.circle.squared

import com.livingpresence.inner.circle.squared.generated.resources.Res
import com.livingpresence.inner.circle.squared.generated.resources.background_image
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getDrawableResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import platform.Foundation.NSData
import platform.Foundation.create
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyDefaultPlaybackRate
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyIsLiveStream
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommand
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandEvent
import platform.MediaPlayer.MPRemoteCommandHandlerStatus
import platform.MediaPlayer.MPRemoteCommandHandlerStatusNoActionableNowPlayingItem
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIImage
import kotlin.math.roundToLong
import kotlin.time.TimeSource

/**
 * Tells the lock screen, Control Center and CarPlay's Now Playing screen what plays, and
 * passes their buttons on to [transport]. What to say and which buttons work is decided in
 * `NowPlaying.kt`; this only hands it to MediaPlayer. Main thread only.
 */
internal class NowPlayingPublisher(
    private val state: StateFlow<EngineState>,
    private val transport: PlayerTransport,
    private val scope: CoroutineScope,
    private val infoCenter: MPNowPlayingInfoCenter = MPNowPlayingInfoCenter.defaultCenter(),
    private val commandCenter: MPRemoteCommandCenter = MPRemoteCommandCenter.sharedCommandCenter(),
    private val loadArtwork: suspend () -> MPMediaItemArtwork? = ::appArtwork,
) {
    private var published: NowPlayingEntry? = null
    private var publishedAt = TimeSource.Monotonic.markNow()
    private var artwork: MPMediaItemArtwork? = null

    /** Call once: the command center keeps every target it is given. */
    fun start() {
        RemoteCommand.entries.forEach { command ->
            command.inCenter().addTargetWithHandler { event -> perform(command, event) }
        }
        val skip = listOf(REMOTE_SKIP_SECONDS)
        commandCenter.skipForwardCommand.preferredIntervals = skip
        commandCenter.skipBackwardCommand.preferredIntervals = skip
        // Enabled is the default, also for commands that nothing answers.
        commandCenter.changePlaybackRateCommand.enabled = false
        commandCenter.nextTrackCommand.enabled = false
        commandCenter.previousTrackCommand.enabled = false
        scope.launch { state.collect { publish(it) } }
        scope.launch {
            artwork = loadArtwork() ?: return@launch
            published?.let { infoCenter.nowPlayingInfo = it.toInfo(artwork) }
        }
    }

    private fun publish(state: EngineState) {
        val enabled = state.enabledCommands()
        RemoteCommand.entries.forEach { command ->
            val target = command.inCenter()
            if (target.enabled != command in enabled) target.enabled = command in enabled
        }
        val next = state.nowPlaying()
        if (!published.isOutdatedBy(next, publishedAt.elapsedNow().inWholeMilliseconds)) return
        published = next
        publishedAt = TimeSource.Monotonic.markNow()
        infoCenter.nowPlayingInfo = next?.toInfo(artwork)
    }

    private fun perform(command: RemoteCommand, event: MPRemoteCommandEvent?): MPRemoteCommandHandlerStatus {
        val positionMs = (event as? MPChangePlaybackPositionCommandEvent)?.let { (it.positionTime * 1000.0).roundToLong() }
        return if (state.value.perform(command, transport, positionMs)) {
            MPRemoteCommandHandlerStatusSuccess
        } else {
            MPRemoteCommandHandlerStatusNoActionableNowPlayingItem
        }
    }

    private fun RemoteCommand.inCenter(): MPRemoteCommand = when (this) {
        RemoteCommand.PLAY -> commandCenter.playCommand
        RemoteCommand.PAUSE -> commandCenter.pauseCommand
        RemoteCommand.TOGGLE -> commandCenter.togglePlayPauseCommand
        RemoteCommand.SKIP_FORWARD -> commandCenter.skipForwardCommand
        RemoteCommand.SKIP_BACKWARD -> commandCenter.skipBackwardCommand
        RemoteCommand.SEEK -> commandCenter.changePlaybackPositionCommand
    }
}

/** This entry in MediaPlayer's terms. */
internal fun NowPlayingEntry.toInfo(artwork: MPMediaItemArtwork?): Map<Any?, Any> = buildMap {
    put(MPMediaItemPropertyTitle, title)
    put(MPMediaItemPropertyArtist, APP_DISPLAY_NAME)
    put(MPNowPlayingInfoPropertyIsLiveStream, isLive)
    put(MPNowPlayingInfoPropertyPlaybackRate, rate)
    put(MPNowPlayingInfoPropertyDefaultPlaybackRate, 1.0)
    durationMs?.let { put(MPMediaItemPropertyPlaybackDuration, it / 1000.0) }
    elapsedMs?.let { put(MPNowPlayingInfoPropertyElapsedPlaybackTime, it / 1000.0) }
    artwork?.let { put(MPMediaItemPropertyArtwork, it) }
}

/** The app's own picture: events have none of their own. Null if it can't be read, as in unit tests. */
private suspend fun appArtwork(): MPMediaItemArtwork? = try {
    val bytes = getDrawableResourceBytes(getSystemResourceEnvironment(), Res.drawable.background_image)
    val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
    val image = UIImage(data = data)
    MPMediaItemArtwork(boundsSize = image.size) { _ -> image }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    println("player: no artwork for the lock screen: ${e.message}")
    null
}
