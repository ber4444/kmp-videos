package com.livingpresence.inner.circle.squared

import android.content.Context
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.cast.Cast
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.cast.MediaRouteButton
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.cast.rememberMediaRouteButtonState
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.cast.framework.CastContext

private const val CAST_TAG = "InnerCircleSquared"

/**
 * Google Cast for the service-owned player: [sessionPlayer] wraps [PlaybackService]'s
 * ExoPlayer in a [CastPlayer], which plays locally until someone picks a Cast device and
 * then moves the current item, position and play state to it.
 *
 * Cast is initialized here, from the service, rather than from `Application.onCreate` as
 * Google's guide suggests. Everything that needs it comes after the service: the player
 * screen draws the Cast button only once its controller has connected, and the media
 * notification's output switcher exists only while the service plays. Starting it here
 * keeps it out of process starts that never play anything, such as WorkManager resuming a
 * download, and keeps the setup inside this module instead of adding public API for
 * `:androidApp` to call.
 */
internal object CastSupport {

    /**
     * Whether this process built a [CastPlayer]. The player screen shows the Cast button
     * only when it did: [MediaRouteButton] throws if Cast was never initialized.
     */
    @Volatile
    var isAvailable: Boolean = false
        private set

    /**
     * The player for the media session: [localPlayer] wrapped in a [CastPlayer], or
     * [localPlayer] itself if Cast can't be set up. Cast is an extra, so a failure here
     * costs the Cast button and nothing else.
     */
    @UnstableApi
    fun sessionPlayer(context: Context, localPlayer: Player): Player {
        val castPlayer = runCatching {
            Cast.getSingletonInstance(context).initialize()
            val remotePlayer = RemoteCastPlayer.Builder(context)
                .setMediaItemConverter(CastStreamConverter())
                .build()
            CastPlayer.Builder(context)
                .setLocalPlayer(localPlayer)
                .setRemotePlayer(remotePlayer)
                .build()
        }.onFailure { Log.w(CAST_TAG, "Cast is unavailable; playing on this device only", it) }
            .getOrNull()
        isAvailable = castPlayer != null
        return castPlayer ?: localPlayer
    }
}

/**
 * Converts items for the Cast receiver, sending the stream's own URL ([forCast]) in place
 * of the URI this device plays.
 *
 * What the phone plays can't be handed to a TV. A synthesized ladder is a `data:` URI
 * built on the phone, and a car plays the `_aac` audio-only chunklist. The receiver gets
 * the feed entry's stream URL instead, which every item the app builds carries in
 * [MediaItem.RequestMetadata.mediaUri]. It then plays only the renditions the server
 * advertises, since the sibling ladder exists only on the phone.
 */
@UnstableApi
internal class CastStreamConverter(
    private val delegate: MediaItemConverter = DefaultMediaItemConverter(),
) : MediaItemConverter {

    override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem =
        delegate.toMediaQueueItem(mediaItem.forCast())

    override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem =
        delegate.toMediaItem(mediaQueueItem)
}

/**
 * This item as a Cast receiver should get it: played from [MediaItem.RequestMetadata.mediaUri]
 * when the item has one, with its media ID, MIME type and metadata unchanged. An item
 * without one is returned as it is.
 */
internal fun MediaItem.forCast(): MediaItem {
    val castUri = requestMetadata.mediaUri ?: return this
    if (localConfiguration?.uri == castUri) return this
    return buildUpon().setUri(castUri).build()
}

/** Whether [this] says playback is on a remote device, such as a Cast receiver. */
internal val DeviceInfo.isRemote: Boolean
    get() = playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE

/**
 * [player]'s [DeviceInfo], updated as playback moves between this device and a Cast
 * device.
 */
@Composable
internal fun rememberDeviceInfo(player: Player): DeviceInfo {
    var deviceInfo by remember(player) { mutableStateOf(player.deviceInfo) }
    DisposableEffect(player) {
        deviceInfo = player.deviceInfo
        val listener = object : Player.Listener {
            override fun onDeviceInfoChanged(info: DeviceInfo) {
                deviceInfo = info
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    return deviceInfo
}

/**
 * The name of the device playback is routed to, when Media3 knows it. Null otherwise,
 * and on this device.
 */
// DeviceInfo carries only a routingControllerId, not a name, so the name comes from the
// Cast session. Main thread only, which composition is.
@androidx.annotation.OptIn(UnstableApi::class)
internal fun DeviceInfo.remoteDeviceName(): String? {
    if (!isRemote) return null
    return runCatching {
        CastContext.getSharedInstance()?.sessionManager?.currentCastSession?.castDevice?.friendlyName
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

/**
 * The Cast button for the player's top bar, in the bar's white.
 *
 * @param onPickerVisibleChange Reports the device picker opening and closing, so the
 *   controls can stay up while it's open. The picker is a dialog over the controls, and
 *   hiding the bar under it would take the button away mid-choice.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun CastButton(onPickerVisibleChange: (Boolean) -> Unit) {
    val state = rememberMediaRouteButtonState()
    val pickerVisible = state.isPickerVisible
    val report by rememberUpdatedState(onPickerVisibleChange)
    LaunchedEffect(pickerVisible) { report(pickerVisible) }
    // A button that leaves with its picker still open (the controls collapsing into PiP)
    // would otherwise leave the controls pinned up for good.
    DisposableEffect(Unit) { onDispose { report(false) } }
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        MediaRouteButton(state = state)
    }
}

/**
 * What the player shows in place of the video while a Cast device plays it.
 *
 * @param deviceName The Cast device's name, or null when Media3 doesn't report one.
 */
@Composable
internal fun CastingCard(deviceName: String?, modifier: Modifier = Modifier) {
    Text(
        text = if (deviceName != null) "Playing on $deviceName" else "Playing on your Cast device",
        color = Color.White,
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.12f))
            .padding(horizontal = 20.dp, vertical = 12.dp),
    )
}
