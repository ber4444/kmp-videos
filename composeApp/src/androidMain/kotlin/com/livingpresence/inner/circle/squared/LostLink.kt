package com.livingpresence.inner.circle.squared

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/**
 * Keeps the service player waiting through a lost connection, so that playback carries on
 * by itself once the connection is back.
 *
 * With Media3's defaults a connection that drops outright ends playback. Every load then
 * fails at once, and after the fourth failure the player fails too, as soon as its buffer
 * runs out. It stays failed when the connection returns, until someone presses Retry or
 * Play: on the phone, in the notification, or at the wheel.
 *
 * Here, a load that fails for want of a connection is tried again for as long as it takes.
 * The player stays in `STATE_BUFFERING` meanwhile, with everything it had: the item, the
 * position, and play or pause as the viewer left it. Failing and preparing again afterwards
 * wouldn't do as well. A failed player drops out of the foreground, and since Android 17 an
 * app in the background may not start its sound again from there.
 *
 * It isn't for ever. Media3 fails a player that has been buffering for 10 minutes without
 * getting anywhere (`DEFAULT_STUCK_BUFFERING_DETECTION_TIMEOUT_MS`), and Retry takes over.
 *
 * Two cases keep Media3's own limits:
 * - **An item that hasn't played yet.** Opened without a connection, it has no quality
 *   ladder, because resolving one takes the network. If it waited, it would come back as
 *   the plain stream. The error's Retry resolves the ladder again.
 * - **Any other error**, such as a refusal by the server. Waiting doesn't help there. An
 *   overloaded server's "not now" (503 and the like) is no refusal, and is waited out as well.
 *
 * Media3 asks for the retry limit as a load starts, before anything has gone wrong, so the
 * limit can't depend on the error. This sets none, and ends a load that shouldn't go on
 * from [getRetryDelayMsFor] instead. As with Media3's limit, that happens only once the
 * player waits: while it still has media to play, a later try may yet succeed.
 *
 * Media3 calls this on its loading and playback threads. [follow] reads the player on its
 * own thread.
 */
@UnstableApi
internal class LostLinkPolicy : DefaultLoadErrorHandlingPolicy() {

    @Volatile
    private var itemHasPlayed = false

    @Volatile
    private var playerWaits = false

    /**
     * How often each load in flight failed for want of a connection and was waited for.
     * Media3 counts those in `errorCount` along with every other failure of the load, so
     * they come off before it is held against the limit: otherwise the first refusal after
     * a long outage would be far past it.
     */
    private val waitedFor = ConcurrentHashMap<Long, Int>()

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = Int.MAX_VALUE

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val delayMs = super.getRetryDelayMsFor(loadErrorInfo)
        // Media3 knows that another try can't help: a playlist that doesn't parse, say.
        if (delayMs == C.TIME_UNSET) return delayMs
        val serverIsBusy = loadErrorInfo.exception.isServerBusy
        if (itemHasPlayed && (serverIsBusy || loadErrorInfo.exception.isLostLink)) {
            LostLink.lost(serverIsBusy)
            waitedFor.merge(loadErrorInfo.loadEventInfo.loadTaskId, 1, Int::plus)
            // An overloaded server gets more time, and not all its viewers at once.
            if (serverIsBusy) return delayMs.coerceAtLeast(1_000L).milliseconds.spreadOut().inWholeMilliseconds
            return delayMs.coerceAtMost(MAX_RETRY_DELAY_MS)
        }
        val limit = super.getMinimumLoadableRetryCount(loadErrorInfo.mediaLoadData.dataType)
        val failures = loadErrorInfo.errorCount - (waitedFor[loadErrorInfo.loadEventInfo.loadTaskId] ?: 0)
        if (itemHasPlayed && failures > limit) LostLink.refused()
        return if (playerWaits && failures > limit) C.TIME_UNSET else delayMs
    }

    /**
     * Media3 bars a tier that answered 500 or 503 for a minute. An overloaded server says that
     * to every tier in turn, so an outage of 25 s left the viewer on 160p for the rest of the
     * minute, on a link that carries 720p. The bar is still there, because one tier can fail by
     * itself, and then the others have to play. It is so short because everything there is to
     * load comes in at once when the server is back: barred for 15 s, 720p missed all of it, and
     * the next 25 s played at 360p. With 1 s that still happened every other time. The last tier
     * left is tried again 0.8 s after the others failed at the earliest, so they are free by then.
     */
    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): LoadErrorHandlingPolicy.FallbackSelection? {
        val selection = super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo) ?: return null
        if (!loadErrorInfo.exception.isServerBusy) return selection
        return LoadErrorHandlingPolicy.FallbackSelection(
            selection.type,
            selection.exclusionDurationMs.coerceAtMost(BUSY_EXCLUSION_MS),
        )
    }

    /** A load finished, or was called off. Only a load that still fails says the link is lost. */
    override fun onLoadTaskConcluded(loadTaskId: Long) {
        waitedFor.remove(loadTaskId)
        LostLink.over()
    }

    /** Follows [player], the one this policy was given to. Call it on the player's thread. */
    fun follow(player: Player) {
        player.addListener(
            object : Player.Listener {
                private var mediaId: String? = null

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    // The swap between the ladder and its audio rendition changes the item but
                    // not the event ([BackgroundAudioSwapper]), and the car does the same.
                    val newId = mediaItem?.mediaId?.takeIf { it.isNotEmpty() }
                    if (newId == null || newId != mediaId) itemHasPlayed = false
                    mediaId = newId
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) itemHasPlayed = true
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    playerWaits = playbackState == Player.STATE_BUFFERING
                }

                override fun onPlayerError(error: PlaybackException) {
                    // Retry opens the event again with a freshly resolved ladder, at the same
                    // place when the connection failed (screenStart).
                    itemHasPlayed = false
                }
            },
        )
    }

    private companion object {
        /**
         * Media3 goes up to 5 s between tries. A try without a connection fails at once and
         * costs next to nothing, and the viewer waits this long after the connection is back.
         */
        const val MAX_RETRY_DELAY_MS = 2_000L

        /** How long a tier is left alone after an overloaded server's answer. */
        const val BUSY_EXCLUSION_MS = 500L
    }
}

/**
 * Whether the service player's last load failed for want of a connection, for the player
 * screen to say so. The screen says it only while the player buffers: until then there is
 * still something to play, and the connection may be back before that runs out.
 */
internal object LostLink {
    private val state = MutableStateFlow(false)
    val isLost: StateFlow<Boolean> = state.asStateFlow()

    /** While [isLost]: there is a connection, but the server said it can't answer now. */
    @Volatile
    var serverIsBusy: Boolean = false
        private set

    /**
     * The server has refused a load as often as Media3 would let it: with a session token that
     * has died, for one. The player goes on asking while it has something to play, 5 s apart by
     * then, and fails at the first refusal after that. [LiveRecovery] needn't wait for it.
     */
    @Volatile
    var isRefused: Boolean = false
        private set

    /** A load failed for want of a connection, or of a server with time for it. Called on any thread. */
    fun lost(serverIsBusy: Boolean = false) {
        this.serverIsBusy = serverIsBusy
        state.value = true
    }

    /** See [isRefused]. Called on any thread. */
    fun refused() {
        isRefused = true
    }

    /** That load got through after all, or was dropped. Called on any thread. */
    fun over() {
        isRefused = false
        state.value = false
    }
}

/**
 * Whether a load failed because there was no connection, or it timed out. An answer from the
 * server, whatever it says, means there is one.
 */
internal val Throwable.isLostLink: Boolean
    get() = generateSequence(this) { it.cause }
        .filterIsInstance<DataSourceException>()
        .firstOrNull()
        ?.let {
            it.reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                it.reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        } ?: false

/** Whether a load failed because the server is overloaded: it answered, with "try later". */
internal val Throwable.isServerBusy: Boolean
    get() = generateSequence(this) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
        ?.let { it.responseCode == 408 || it.responseCode == 429 || it.responseCode >= 500 }
        ?: false
