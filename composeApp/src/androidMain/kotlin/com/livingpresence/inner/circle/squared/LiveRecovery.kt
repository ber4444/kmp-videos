package com.livingpresence.inner.circle.squared

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.livingpresence.mediakit.ProbedRendition
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Loads a live event again by itself after the player has failed, as iOS and the web do.
 *
 * [LostLinkPolicy] keeps the player waiting through a lost connection and an overloaded
 * server. What still fails it is an event that won't open, a session token that has died, and
 * a playlist that stops growing. The screen used to show an error with a Retry button then,
 * and at a live event somebody would have to press it over and over. Retry resolves the event
 * afresh, so this does nothing else than press it, when [GiveUpRecovery] says it can help.
 *
 * Only for live events. A recording can wait for its viewer.
 */
internal class LiveRecovery(
    private val player: Player,
    httpClient: HttpClient,
    url: String,
    isLiveInFeed: () -> Boolean,
    private val reload: () -> Unit,
) {
    /** The player, or the feed, has called this a live event. It stays one as the player fails. */
    var isLive: Boolean by mutableStateOf(isLiveInFeed())
        private set

    private val pulse = LivePulse(
        url = url,
        isLive = { isLive },
        clock = SystemClock::elapsedRealtime,
        fetch = { httpClient.askForPlaylist(it) },
    )

    val recovery = GiveUpRecovery(
        player = object : GiveUpPlayer {
            override fun hasGivenUp() = player.playerError != null || isRefusedAndEmpty()
            override fun wantsToPlay() = player.playWhenReady
            override fun isPlaying() = player.isPlaying
            override fun isStalled() = false // Media3 waits, and fails if it must: never silent.
            override fun loadProgress() = 0.0
            override suspend fun reloadAndPlay() {
                reload()
                // The player keeps its error until the screen has the fresh ladder and sets it.
                withTimeoutOrNull(RELOAD_TAKES) { while (hasGivenUp()) delay(LOOK_EVERY) }
            }
        },
        askForStream = pulse::ask,
        retryDelays = { GiveUpRecovery.LIVE_RETRY_DELAYS },
        maxReloads = { GiveUpRecovery.LIVE_MAX_RELOADS },
        spread = { it.spreadOut() },
        graceMs = { GiveUpRecovery.LIVE_GRACE_MS },
    )

    /** Nothing is left to play and nothing more will come, although the player hasn't failed yet. */
    private fun isRefusedAndEmpty() =
        LostLink.isRefused && player.playbackState == Player.STATE_BUFFERING && player.playWhenReady

    /** Playback has failed, and the viewer doesn't need to do anything about it. */
    val handlesFailure: Boolean get() = isLive && recovery.state != RecoveryState.STOPPED

    val isReconnecting: Boolean get() = isLive && recovery.state == RecoveryState.RECONNECTING

    private val ladderUpgrade = LadderUpgrade()
    private var lastError: PlaybackException? = null

    /** Follows the player until cancelled. [upgrade] looks for a ladder with a lower tier. */
    suspend fun follow(renditions: () -> List<ProbedRendition>?, upgrade: () -> Unit) = kotlinx.coroutines.coroutineScope {
        while (true) {
            if (player.isCurrentMediaItemLive) isLive = true
            val now = SystemClock.elapsedRealtime()
            val error = player.playerError
            if (error !== lastError && error?.isStuckPlaylist == true) pulse.stoodStill()
            lastError = error
            if (isLive) recovery.check(now, this)
            val isFrozen = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
            if (ladderUpgrade.look(now, isFrozen, renditions())) upgrade()
            delay(LOOK_EVERY)
        }
    }

    private companion object {
        val LOOK_EVERY = 250.milliseconds
        val RELOAD_TAKES = 15.seconds
    }
}

/**
 * Whether the player failed because a live playlist stopped growing. The screen's player is a
 * controller, which gets the service's error with its code and message but not always its cause.
 */
private val PlaybackException.isStuckPlaylist: Boolean
    get() = errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED

@Composable
internal fun rememberLiveRecovery(
    player: Player,
    httpClient: HttpClient,
    url: String,
    renditions: List<ProbedRendition>?,
    onReload: () -> Unit,
    onUpgrade: () -> Unit,
): LiveRecovery {
    val reload by rememberUpdatedState(onReload)
    val upgrade by rememberUpdatedState(onUpgrade)
    val tiers by rememberUpdatedState(renditions)
    val recovery = remember(player, url) {
        LiveRecovery(player, httpClient, url, { PublishedFeed.findByStreamUrl(url)?.isLive == true }, { reload() })
    }
    LaunchedEffect(recovery) { recovery.follow({ tiers }, { upgrade() }) }
    return recovery
}
