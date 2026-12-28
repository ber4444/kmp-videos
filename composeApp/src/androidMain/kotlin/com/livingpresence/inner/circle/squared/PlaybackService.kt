package com.livingpresence.inner.circle.squared

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSchemeDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the playback [ExoPlayer] + [MediaSession] so playback survives config
 * changes and continues in the background (audio-only tier) or PiP.
 *
 * The foreground player screen binds via a [androidx.media3.session.MediaController]
 * (which implements [androidx.media3.common.Player], so it renders to a surface).
 * The screen resolves the ABR ladder just-in-time and hands the service a
 * `data:`-URI media item (the synthesized multivariant playlist); this service
 * player reads it via [DataSchemeDataSource] so genuine ABR keeps working under
 * service ownership.
 *
 * It is a [MediaLibraryService] rather than a plain session service so Android Auto can
 * browse and play the feed and the downloads: see [CarLibraryCallback]. The car binds it over
 * `android.media.browse.MediaBrowserService`, which is why the manifest exports it.
 */
internal class PlaybackService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null

    /** Browse loads and media-ID resolution for the car; cancelled with the service. */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var httpClient: HttpClient? = null

    /** Where the download controller learns what this plays. */
    private var nowInPlayer: MutableStateFlow<String?>? = null

    /**
     * Builds a [androidx.media3.datasource.DataSource.Factory] that prefers the
     * download [SimpleCache], then falls back to HTTP, with `data:` scheme support
     * for the synthesized-ladder multivariant playlist. Downloaded events thus
     * play from disk (airplane-mode playback is the acceptance test).
     */
    @UnstableApi
    private fun playbackDataSourceFactory(): androidx.media3.datasource.DataSource.Factory {
        val upstream = DefaultDataSource.Factory(
            this,
            DataSource.Factory { DataSchemeDataSource() },
        )
        return runCatching { DownloadCenter.get(this).cacheDataSourceFactory() }
            .getOrElse { upstream }
    }

    @UnstableApi
    override fun onCreate() {
        super.onCreate()

        // A small window (Picture in Picture, split screen) loads a smaller tier still.
        val trackSelector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(
            this,
            ViewportTrackSelection.Factory { PlayerViewport.size },
        )
        // FU-5: viewport-aware ABR. Cap the highest decoded video to what the
        // physical display can actually show, so the player never decodes a
        // rendition larger than the screen (saves bandwidth + decode on the
        // synthesized ladder and demo streams). `setViewportSizeToPhysicalDisplaySize`
        // resolves the physical display size itself, so no Context and no manual
        // WindowMetrics wiring is needed (the Context-taking overload is deprecated
        // as of media3 1.11).
        // No-op when a master advertises a single variant ≤ display (this server's
        // one-720p master), correct on multi-rung ladders. `orientationMayChange`
        // keeps the constraint valid after rotation by taking the max orientation.
        trackSelector.setParameters(
            trackSelector.buildUponParameters()
                .setViewportSizeToPhysicalDisplaySize(/* orientationMayChange = */ true)
                .build(),
        )
        // A lost connection doesn't end playback: the player waits for it to come back.
        val lostLinkPolicy = LostLinkPolicy()
        // The one the player would take by itself, named because the sound-only fallback reads it.
        val bandwidthMeter = DefaultBandwidthMeter.getSingletonInstance(this)
        val player = ExoPlayer.Builder(this)
            // A custom RenderersFactory taps decoded PCM (via a TeeAudioProcessor)
            // without touching playback, and leaves the built-in text renderer
            // enabled so CEA-608/708 would also surface if a stream carried them.
            // The tap feeds the process-singleton CaptionAudioRouter, which streams
            // audio to the selected cloud ASR provider (Deepgram/Soniox); it's
            // started/stopped lazily from the player screen's CC toggle (not here).
            .setRenderersFactory(
                TranscriptionRenderersFactory(this, CaptionAudioRouter.get().asPcmTapSink()),
            )
            .setTrackSelector(trackSelector)
            .setBandwidthMeter(bandwidthMeter)
            .setLoadControl(MemoryGovernor.adaptiveLoadControl(this))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(this)
                    .setDataSourceFactory(
                        // Prefer the download cache for playback (downloaded events
                        // play from disk — airplane-mode is the acceptance test),
                        // falling back to HTTP, with data: scheme support for the
                        // synthesized-ladder multivariant playlist.
                        playbackDataSourceFactory(),
                    )
                    .setLoadErrorHandlingPolicy(lostLinkPolicy),
            )
            .build()
        lostLinkPolicy.follow(player)
        // After an outage, someone who was watching live goes back to live.
        player.keepLive()
        // Losing the decoder, as on entering Android XR's Full Space, doesn't end playback either.
        player.recoverLostDecoder()

        val sessionActivityIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?.let { intent ->
                PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE,
                )
            }

        val client = createHttpClient().also { httpClient = it }
        val lastPlayed = LastPlayedStore.create(this)
        // Created here too, not only by the gallery: a car that starts the app has no gallery,
        // and the concerts it loads may show that a download is out of date.
        nowInPlayer = runCatching { AndroidDownloadController.get(this) }.getOrNull()?.playing
            ?.also(player::reportUriTo)
        // Remember the feed entry or download that is playing, whoever started it, so the
        // car's play button can bring it back after the playlist is gone.
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    mediaItem?.mediaId
                        ?.takeIf(CarMediaIds::isResumable)
                        ?.let { lastPlayed.mediaId = it }
                    // Something to play needs the controls a fatal library error takes away.
                    if (mediaItem != null) session?.clearReplicatedLibraryError()
                }
            },
        )
        // The same download index the gallery reads. Off the main thread, because it is a
        // SQLite query and the car asks for it on every browse of the root.
        val downloadCenter = runCatching { DownloadCenter.get(this) }.getOrNull()
        val downloads = CarDownloads(
            states = {
                withContext(Dispatchers.IO) {
                    downloadCenter?.indexSnapshot()?.mapValues { (_, state) -> state.toCommon() }.orEmpty()
                }
            },
            indexChanges = downloadCenter?.changes ?: emptyFlow(),
        )
        val itemResolver = CarItemResolver(this, client)
        val callback = CarLibraryCallback(
            appPackageName = packageName,
            scope = serviceScope,
            catalog = CarCatalog(client, networkReturns = networkReturns(this)),
            downloads = downloads,
            resolveItem = itemResolver::resolve,
            lastPlayed = lastPlayed,
            // The car's "connect on your phone" message opens what the notification opens.
            openApp = sessionActivityIntent,
        )

        val sessionBuilder = MediaLibrarySession.Builder(this, player, callback)
            // Android Auto shows a library error's message only when the platform session
            // reads STATE_ERROR. With Media3's default non-fatal copy, the car's "connect on
            // your phone" message (nothingToListError) stayed a bare "No items" on the DHU.
            // A fatal copy also takes every action off the session until it clears, so
            // that error is raised only with nothing loaded, and the listener above clears it
            // as soon as something is.
            .setLibraryErrorReplicationMode(MediaLibrarySession.LIBRARY_ERROR_REPLICATION_MODE_FATAL)
        sessionActivityIntent?.let { sessionBuilder.setSessionActivity(it) }
        val librarySession = sessionBuilder.build()
        session = librarySession
        // A sign-in or sign-out on the phone, or a download finishing, reaches a connected
        // car's lists.
        serviceScope.launch { callback.notifyChanges(librarySession) }

        // Plugged into Android Auto, the phone plays audio only: what it is showing goes to
        // the car's audio-only item, as if the car had picked it, and plays on through the
        // pause Android Auto's audio focus causes. See CarProjection.
        CarProjection.watch(this)
        serviceScope.launch {
            player.followCarConnection(CarProjection.connected, callback::onCarConnected)
        }

        // While the player screen can't be seen, or the link can't carry a picture, play only the
        // audio. Here rather than in the screen, whose activity may be destroyed as soon as it
        // is hidden.
        serviceScope.launch {
            player.followPlayerScreen(
                screen = PlayerScreenStream.state,
                inCar = CarProjection.connected,
                link = LinkGauge(
                    estimate = bandwidthMeter::getBitrateEstimate,
                    // Off the main thread: it reads a whole playlist, a long one for a long event.
                    measure = { chunklist -> withContext(Dispatchers.IO) { client.measureLink(chunklist) } },
                ),
                resolve = itemResolver::resolveLadder,
            )
        }

        // Does nothing unless the build was made with -PplaybackMeter=true.
        PlaybackMeter.attach(player, serviceScope, CarProjection.connected)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        nowInPlayer?.value = null
        serviceScope.cancel()
        httpClient?.close()
        httpClient = null
        super.onDestroy()
    }
}
