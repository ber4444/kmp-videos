package com.livingpresence.inner.circle.squared

import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Owns playback on iOS, as `PlaybackService` does on Android: one stream at a time, played
 * by an [IosPlayback]. The player screen, the lock screen and CarPlay all go through it.
 *
 * It outlives the composition, but not the viewer's interest: playback ends when the last
 * player screen that shows it goes, by its close button or any other way. What a car started
 * has no screen, and plays until [stop], or until a screen that opened it goes.
 *
 * Main thread only.
 */
internal object IosPlaybackEngine : PlayerTransport {
    private val mutableState = MutableStateFlow(EngineState())

    /** What is playing now, for everything but the player screen, which reads [IosPlayback]. */
    val state: StateFlow<EngineState> = mutableState.asStateFlow()

    /** The URL that is playing, or null. A download isn't removed while its address plays. */
    val playingUrl: Flow<String?> = state.map { it.item?.url }.distinctUntilChanged()

    private var current: IosPlayback? = null
    private var nowPlaying: NowPlayingPublisher? = null

    /** Remembers each feed entry as it starts, for a car's play button. */
    private val lastPlayed = LastPlayedEvent()

    /**
     * What a player screen shows for [url]: what is already playing it, started by a car for
     * example, or else a new playback in place of the current one. It plays either way. The
     * screen calls [IosPlayback.attachScreen] once it is up, and [release] as it goes.
     */
    fun open(url: String): IosPlayback {
        val entry = PublishedFeed.findByStreamUrl(url)
        val item = EngineItem(
            url,
            title = entry?.title ?: titleFor(url),
            eventNumber = entry?.eventNumber,
            recordingMs = if (entry != null) entry.recordingMs else RecordingTag.lengthIn(url),
        )
        playing(item)?.let {
            it.play()
            return it
        }
        return start(item, audioOnly = false, wantsVideo = false)
    }

    /**
     * The current playback, if it is of [item]. A download is only while it still is what
     * [item] means: its address may have moved on to the next concert.
     */
    private fun playing(item: EngineItem): IosPlayback? = current?.takeIf {
        it.item.url == item.url && (it.localFile == null || it.localFile == IOSDownloads.localFileFor(item))
    }

    /**
     * Plays [item] with no screen of the app, for a car. Without [wantVideo] only the sound
     * is downloaded, unless a player screen shows the same stream.
     */
    fun play(item: EngineItem, wantVideo: Boolean) {
        val playing = playing(item)
        if (playing != null) {
            playing.showVideoOutsideTheApp(wantVideo)
            playing.play()
        } else {
            start(item, audioOnly = !wantVideo, wantsVideo = wantVideo)
        }
    }

    private fun start(item: EngineItem, audioOnly: Boolean, wantsVideo: Boolean): IosPlayback {
        current?.stop()
        if (nowPlaying == null) {
            nowPlaying = NowPlayingPublisher(state, this, MainScope()).also { it.start() }
        }
        item.eventNumber?.let { lastPlayed.eventNumber = it }
        val playback = IosPlayback(item, MainScope(), wantsVideo) {
            if (it === current) mutableState.value = it.state
        }
        current = playback
        playback.start(audioOnly)
        mutableState.value = playback.state
        return playback
    }

    /**
     * A player screen that showed [playback] has gone. A screen that opens the same stream
     * before the old one has faded out shares its playback, so only the last one ends it.
     */
    fun release(playback: IosPlayback) {
        val last = playback.detachScreen()
        if (last && playback === current) stop()
    }

    override fun play() {
        current?.play()
    }

    override fun pause() {
        current?.pause()
    }

    override fun seekTo(positionMs: Long) {
        current?.seekTo(positionMs)
    }

    /** Ends playback, and clears the lock screen. */
    fun stop() {
        current?.stop()
        current = null
        mutableState.value = EngineState()
    }
}
