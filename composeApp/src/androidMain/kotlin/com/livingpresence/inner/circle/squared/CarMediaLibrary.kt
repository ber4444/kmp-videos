package com.livingpresence.inner.circle.squared

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import com.livingpresence.inner.circle.squared.discord.DiscordIdentity
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/*
 * Android Auto support, as a media (audio) app.
 *
 * Android Auto runs parked *games* only; video is not a parked category there, and a
 * build that declares CAR_LAUNCHER for it is rejected at Play review. What Android Auto
 * does run is media apps, through the browse tree of an exported MediaLibraryService.
 * The car draws its own launcher icon, browse list and now-playing screen from that, and
 * sends transport controls over the same connection. So in a car the app is a concert
 * radio: the feed as a list, the audio-only rendition, controls from the dash, and no
 * live captions. The phone's finished downloads get a list of their own, played from
 * disk, so a car with no signal still has something to play.
 *
 * The browse tree, whose browsable root children Android Auto shows as tabs:
 *
 *     root
 *     ├── feed        (event:N rows; see CarCatalog)
 *     └── downloads   (download:N rows; see CarDownloads; only when it has any)
 */

/** Media IDs the car browses and plays by. */
internal object CarMediaIds {
    const val ROOT: String = "root"
    const val FEED: String = "feed"
    const val DOWNLOADS: String = "downloads"

    /** The row an empty feed has instead of events. See [toCarItem]. */
    const val NOTE: String = "note"
    private const val EVENT_PREFIX = "event:"
    private const val DOWNLOAD_PREFIX = "download:"

    fun forEvent(eventNumber: Int): String = "$EVENT_PREFIX$eventNumber"

    fun eventNumberOf(mediaId: String): Int? = numberAfter(EVENT_PREFIX, mediaId)

    /**
     * A download's row. A scheme of its own rather than `event:N`, because the two play
     * differently: an event resolves its ladder over the network, a download plays the
     * rendition it stored.
     */
    fun forDownload(eventNumber: Int): String = "$DOWNLOAD_PREFIX$eventNumber"

    fun downloadNumberOf(mediaId: String): Int? = numberAfter(DOWNLOAD_PREFIX, mediaId)

    /** Whether [mediaId] is a row that "play" with nothing loaded can bring back. */
    fun isResumable(mediaId: String): Boolean = eventNumberOf(mediaId) != null || downloadNumberOf(mediaId) != null

    private fun numberAfter(prefix: String, mediaId: String): Int? =
        if (mediaId.startsWith(prefix)) mediaId.removePrefix(prefix).toIntOrNull() else null
}

/**
 * What the car's Downloads folder may list: the phone's completed downloads, read from
 * the download index on disk, so the list loads with no network at all.
 *
 * It lists only what the phone's own offline gallery would. The gallery shows one feed's
 * downloads at a time ([visibleIn]): the members' only in the member feed, which a viewer
 * reaches once `:server` has admitted their Discord account, and the concerts' only in
 * the public concerts, which anyone may open. The car has no gallery, so it asks
 * [memberSignedIn] instead, which defaults to [DiscordIdentity.connected]: that holds a
 * token only after admission, only for this process, and drops it on sign-out. While it
 * holds one the car lists the members' downloads, and otherwise the concerts'. From a
 * cold start with no signal that means concerts only, as on the phone, whose sign-in
 * needs the network to re-check membership.
 *
 * @param states Every download the index knows, keyed by event number.
 * @param indexChanges Emits when a download completes, fails or is removed.
 */
internal class CarDownloads(
    private val states: suspend () -> Map<Int, EventDownloadState>,
    private val indexChanges: Flow<Unit>,
    private val memberSignedIn: StateFlow<Boolean> = DiscordIdentity.connected,
) {
    /** Emits when what [events] returns may have changed: the index, or who is signed in. */
    val changes: Flow<Unit> = merge(indexChanges, memberSignedIn.drop(1).map { })

    /** Completed downloads this viewer may see, with the URL and title each was stored with. */
    suspend fun events(): List<EventInfo> {
        val feed = if (memberSignedIn.value) FeedSource.DISCORD else FeedSource.CONCERTS
        return states().visibleIn(feed).values.toOfflineEvents()
    }

    suspend fun find(eventNumber: Int): EventInfo? = events().firstOrNull { it.eventNumber == eventNumber }
}

/**
 * Why the car has nothing to list, as a row in the Feed tab: when the next concert is, if that
 * is known, and that signing in on the phone fills the feed ([CarCatalog.nothingToList]).
 *
 * A row, not an error. Android Auto draws an error's message only if the session already
 * reads STATE_ERROR when it opens the app. Opened from the car's app list before Android Auto
 * had loaded it, the message came too late: on the DHU (Android Auto 18.2) the car said a bare
 * "No items" and kept to it, even when told to load again. A fatal error, the only kind it
 * draws, also takes the session's controls away.
 *
 * Android Auto lets a driver tap any row, playable or not, and opens it as a folder. So the
 * row has a page: the feed's own rows, which are this one again until there is an event.
 */
internal fun CarNote.toCarItem(): MediaItem = MediaItem.Builder()
    .setMediaId(CarMediaIds.NOTE)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            .build(),
    )
    .build()

/** The browse root. Its children are folders, which Android Auto shows as tabs. */
internal fun carRootItem(): MediaItem = carFolderItem(CarMediaIds.ROOT, APP_DISPLAY_NAME)

/** The feed's tab. */
internal fun carFeedFolder(): MediaItem = carFolderItem(CarMediaIds.FEED, "Feed")

/** The downloads' tab. */
internal fun carDownloadsFolder(): MediaItem = carFolderItem(CarMediaIds.DOWNLOADS, "Downloads")

private fun carFolderItem(mediaId: String, title: String): MediaItem = MediaItem.Builder()
    .setMediaId(mediaId)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            .build(),
    )
    .build()

/** A feed entry as a browse-list row: metadata only, resolved to a stream on play. */
internal fun EventInfo.toCarItem(): MediaItem = MediaItem.Builder()
    .setMediaId(CarMediaIds.forEvent(eventNumber))
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(APP_DISPLAY_NAME)
            .setSubtitle(if (isLive) "Live" else null)
            .setArtworkUri(APP_ARTWORK_URI)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build(),
    )
    .build()

/**
 * A download as a browse-list row. Android Auto marks it downloaded from the
 * [MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS] extra.
 */
internal fun EventInfo.toCarDownloadItem(): MediaItem = MediaItem.Builder()
    .setMediaId(CarMediaIds.forDownload(eventNumber))
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(APP_DISPLAY_NAME)
            .setArtworkUri(APP_ARTWORK_URI)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(
                Bundle().apply {
                    putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
                },
            )
            .build(),
    )
    .build()

/**
 * A download as the car plays it: the exact rendition URI the download was stored under,
 * so the player's cache-first data source ([DownloadCenter.cacheDataSourceFactory]) reads
 * every playlist and segment from disk. It is never resolved again, not even with signal:
 * disk costs nothing and does not drop out between cell towers.
 */
internal fun EventInfo.toCarDownloadPlayback(): MediaItem =
    playbackMediaItem(uri = streamUrl, title = title, mediaId = CarMediaIds.forDownload(eventNumber))

/**
 * One page of a list, as Media3's paged browse asks for it. Computed in [Long] because
 * Android Auto asks for a page size of [Int.MAX_VALUE] to mean "all of it".
 */
internal fun <T> List<T>.browsePage(page: Int, pageSize: Int): List<T> {
    if (page < 0 || pageSize <= 0) return emptyList()
    val from = page.toLong() * pageSize
    if (from >= size) return emptyList()
    val to = minOf(size.toLong(), from + pageSize)
    return subList(from.toInt(), to.toInt())
}

/**
 * What a car plays from a resolved ladder: the audio-only rendition's own playlist.
 *
 * Disabling the video track is not enough on its own. ExoPlayer drops the audio-only
 * variants from a multivariant playlist that also lists video variants ("likely to be
 * audio only", in `HlsMediaPeriod`). With video disabled it keeps loading the first
 * variant, which in this ladder is 720p, just for the audio muxed into it: about 1 Mbps
 * of video downloaded and never decoded. Played as a media playlist, the `_aac` chunklist
 * loads only the ~51 kbps audio segments.
 *
 * With no ladder (offline, playing a download from the cache; or a stream with no
 * siblings) the resolved URI is all there is, and the car plays it with video disabled.
 */
internal fun LadderMediaSourceBuilder.ItemResult.carPlaybackUri(): String = audioOnlyUri() ?: mediaItemUri

/**
 * The audio-only rendition's own chunklist, or null with no ladder. The car plays it, and
 * the phone swaps to it while its player screen is hidden ([BackgroundAudioPolicy]).
 */
internal fun LadderMediaSourceBuilder.ItemResult.audioOnlyUri(): String? =
    renditions?.firstOrNull { it.isAudioOnly }?.chunklistUri

/**
 * Turns a feed entry into a playable item for the car: the ladder is resolved the way
 * the player screen does it, and [carPlaybackUri] picks its audio-only rendition.
 */
internal class CarItemResolver(
    private val context: Context,
    private val httpClient: HttpClient,
) {
    suspend fun resolve(event: EventInfo): MediaItem = playbackMediaItem(
        uri = resolveLadder(event.streamUrl, event).carPlaybackUri(),
        title = event.title,
        mediaId = CarMediaIds.forEvent(event.eventNumber),
    )

    /** The ladder for a [url] the player screen was opened with. */
    suspend fun resolveLadder(url: String): LadderMediaSourceBuilder.ItemResult =
        resolveLadder(url, PublishedFeed.findByStreamUrl(url))

    /** The ladder for the feed [entry] at [url], or [url] itself when it isn't a numbered event's. */
    private suspend fun resolveLadder(url: String, entry: EventInfo?): LadderMediaSourceBuilder.ItemResult {
        val config = MediaKitConfig.forStreamUrl(url) ?: MediaKitConfig.Default
        val builder = LadderMediaSourceBuilder(context, config)
        val eventNumber = parseEventNumber(url) ?: return builder.resolvePlain(url, entry)
        return builder.resolveForEvent(eventNumber, LadderResolver(httpClient, config), fallbackUrl = url, entry = entry)
    }
}

/** The last feed entry or download played, so "play" on a car with nothing loaded resumes it. */
internal class LastPlayedStore(private val prefs: SharedPreferences) {
    var mediaId: String?
        get() = prefs.getString(KEY_MEDIA_ID, null)
        set(value) {
            prefs.edit().putString(KEY_MEDIA_ID, value).apply()
        }

    companion object {
        private const val PREFS_NAME = "car_playback"
        private const val KEY_MEDIA_ID = "last_media_id"

        fun create(context: Context): LastPlayedStore =
            LastPlayedStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}

/**
 * Whether connecting to a car takes over what the phone is playing: a stream that is loaded
 * and still has video on. A car's own item has video off already, and so does the screen's
 * fallback for a stream with no audio rendition.
 */
internal fun handsOverOnConnect(now: NowPlaying, videoTrackDisabled: Boolean): Boolean =
    !videoTrackDisabled &&
        (now.playbackState == Player.STATE_BUFFERING || now.playbackState == Player.STATE_READY)

/**
 * The library side of [PlaybackService]: what a car may browse, how it turns a media ID
 * into a stream, and what "play" does when nothing is loaded.
 *
 * The service is exported so Android Auto can bind it, which lets any installed app
 * connect. Browsing, playing by media ID and resumption are therefore limited to this
 * app and to controllers the system trusts with media control
 * ([MediaSession.ControllerInfo.isTrusted]: Android Auto and System UI among them). An
 * untrusted app learns nothing about the feed or the downloads, member streams included.
 * Plain transport controls stay open to everyone, as they already were through the
 * platform session.
 */
@UnstableApi
internal class CarLibraryCallback(
    private val appPackageName: String,
    private val scope: CoroutineScope,
    private val catalog: CarCatalog,
    private val downloads: CarDownloads,
    private val resolveItem: suspend (EventInfo) -> MediaItem,
    private val lastPlayed: LastPlayedStore,
    private val stopCaptions: () -> Unit = { CaptionAudioRouter.get().disable() },
    private val carConnected: () -> Boolean = { CarProjection.connected.value },
) : MediaLibrarySession.Callback {

    /** Bringing back the last item for a play/pause key. See [onMediaButtonEvent]. */
    private var keyResume: Job? = null

    private fun isOwnApp(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == appPackageName

    /**
     * Whether playback [controller] starts is only listened to: someone other than the app
     * started it, or the phone is connected to a car. A hardware play key needs the second
     * half. Media3 passes it on as the app's own notification controller, so a download
     * resumed from the car's play key decoded its video on a locked phone.
     */
    private fun isForListening(controller: MediaSession.ControllerInfo): Boolean =
        !isOwnApp(controller) || carConnected()

    private fun mayBrowse(controller: MediaSession.ControllerInfo): Boolean =
        isOwnApp(controller) || controller.isTrusted

    /**
     * Playback someone other than the app starts is for listening: no video decode, and no
     * live captions. So is all playback while the phone projects to a car. A caption session
     * left on from the phone's player screen would otherwise keep streaming the car's audio
     * to the recognizer, billed per minute, with no screen to show the captions on.
     */
    private fun handOverToCar(player: androidx.media3.common.Player) {
        player.setVideoTrackDisabled(true)
        stopCaptions()
    }

    /**
     * Tells each browser subscribed to a folder to fetch it again when what it lists
     * changes. Runs until cancelled.
     *
     * - The feed folder, and the page of the row it has when empty, whenever the [catalog]
     *   changes. Without this a car keeps the list it loaded when it connected. On a cold
     *   start that is the public concerts, or the [CarNote] when there are none, and signing
     *   in on the phone would not reach the car until it reconnected.
     * - The Downloads folder, whenever a download completes or goes away, or a member
     *   signs in or out on the phone, which switches whose downloads it lists.
     * - The root, when the Downloads folder gains its first entry or loses its last,
     *   because the tab shows only with something in it. Not on every download change,
     *   so a car showing the list is not told its tabs changed when they didn't.
     *
     * It also has the [catalog] look for a concert that is due while a car is subscribed,
     * which counts as a feed change once it is found.
     *
     * A browser can subscribe only through [onGetItem] (Media3's default [onSubscribe]
     * asks it), so untrusted apps are never subscribed. The [mayBrowse] check here keeps
     * the rule visible where the notification goes out. Rows are playable leaves with no
     * children of their own.
     */
    suspend fun notifyChanges(session: MediaLibrarySession): Unit = coroutineScope {
        launch {
            catalog.changes.collect {
                session.notifySubscribers(CarMediaIds.FEED)
                session.notifySubscribers(CarMediaIds.NOTE)
            }
        }
        launch {
            catalog.lookForDueConcerts(
                mayLook = {
                    !session.player.isPlaying &&
                        listOf(CarMediaIds.ROOT, CarMediaIds.FEED)
                            .any { session.getSubscribedControllers(it).any(::mayBrowse) }
                },
            )
        }
        launch {
            var listedDownloads = hasDownloads()
            downloads.changes.collect {
                session.notifySubscribers(CarMediaIds.DOWNLOADS)
                val hasDownloads = hasDownloads()
                if (hasDownloads != listedDownloads) session.notifySubscribers(CarMediaIds.ROOT)
                listedDownloads = hasDownloads
            }
        }
    }

    private fun MediaLibrarySession.notifySubscribers(parentId: String) {
        getSubscribedControllers(parentId)
            .filter(::mayBrowse)
            // The count is unknown without loading the list: an empty feed means
            // fetching the concerts. The car asks for the children anyway.
            .forEach { browser -> notifyChildrenChanged(browser, parentId, Int.MAX_VALUE, null) }
    }

    /** The root's folders. They need no network: the Feed tab says itself when it is empty. */
    private suspend fun rootRows(): List<MediaItem> =
        listOfNotNull(carFeedFolder(), carDownloadsFolder().takeIf { hasDownloads() })

    /** The feed's events, or the one row that says why there are none. */
    private suspend fun feedRows(): List<MediaItem> =
        catalog.events().map { it.toCarItem() }.ifEmpty { listOf(catalog.nothingToList().toCarItem()) }

    /** Whether the Downloads tab has anything in it. An unreadable index reads as no. */
    private suspend fun hasDownloads(): Boolean =
        runCatchingNonCancellation { downloads.events() }.getOrDefault(emptyList()).isNotEmpty()

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
        if (mayBrowse(browser)) {
            LibraryResult.ofItem(carRootItem(), params)
        } else {
            LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED)
        },
    )

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!mayBrowse(browser)) {
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
        }
        val rows: suspend () -> List<MediaItem> = when (parentId) {
            CarMediaIds.ROOT -> {
                { rootRows() }
            }
            CarMediaIds.FEED, CarMediaIds.NOTE -> {
                { feedRows() }
            }
            CarMediaIds.DOWNLOADS -> {
                { downloads.events().map { it.toCarDownloadItem() } }
            }
            else -> return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        }
        return scope.listenableFuture {
            runCatchingNonCancellation { rows() }.fold(
                onSuccess = { items ->
                    // A page past the end of a list is empty, which is not an error.
                    LibraryResult.ofItemList(items.browsePage(page, pageSize), params)
                },
                // The car shows its own "couldn't load" state for an error, where an
                // empty list would claim there is nothing to listen to. A feed that can't
                // load fails only its own tab.
                onFailure = { LibraryResult.ofError(SessionError.ERROR_IO) },
            )
        }
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (!mayBrowse(browser)) {
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
        }
        when (mediaId) {
            CarMediaIds.ROOT -> return Futures.immediateFuture(LibraryResult.ofItem(carRootItem(), null))
            CarMediaIds.FEED -> return Futures.immediateFuture(LibraryResult.ofItem(carFeedFolder(), null))
            CarMediaIds.DOWNLOADS -> return Futures.immediateFuture(LibraryResult.ofItem(carDownloadsFolder(), null))
        }
        val downloadNumber = CarMediaIds.downloadNumberOf(mediaId)
        val eventNumber = CarMediaIds.eventNumberOf(mediaId)
        val row: suspend () -> MediaItem? = when {
            mediaId == CarMediaIds.NOTE -> {
                { catalog.nothingToList().toCarItem() }
            }
            downloadNumber != null -> {
                { downloads.find(downloadNumber)?.toCarDownloadItem() }
            }
            eventNumber != null -> {
                { catalog.find(eventNumber)?.toCarItem() }
            }
            else -> return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        }
        return scope.listenableFuture {
            runCatchingNonCancellation { row() }.fold(
                onSuccess = { item ->
                    item?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                },
                onFailure = { LibraryResult.ofError(SessionError.ERROR_IO) },
            )
        }
    }

    /**
     * Items arrive two ways. The app's own player screen hands over a resolved URI; a
     * car hands over only a media ID from the browse list, which is resolved here ([resolveById]).
     *
     * Only the app's own screen has a surface. An item anyone else starts is resolved to
     * the audio-only rendition ([carPlaybackUri]) and handed over with [handOverToCar].
     * The app's own items leave track selection and captions alone: the player screen
     * owns both while it is up. Except while the phone projects to a car: then a feed
     * event the screen opens becomes the car's item for it too, at the position the screen
     * asked for, and anything else plays with video off.
     */
    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> {
        val needsResolving = mediaItems.any { it.localConfiguration == null }
        if (needsResolving && !mayBrowse(controller)) {
            return Futures.immediateFailedFuture(SecurityException("Not allowed to play by media ID"))
        }
        val ownInCar = isOwnApp(controller) && carConnected()
        if (!isOwnApp(controller) || ownInCar) handOverToCar(mediaSession.player)
        if (!needsResolving && !ownInCar) return Futures.immediateFuture(mediaItems)
        return scope.listenableFuture {
            mediaItems.map { item ->
                when {
                    item.localConfiguration == null -> resolveById(item.mediaId)
                    ownInCar -> carItemFor(item)
                    else -> item
                }
            }.toMutableList()
        }
    }

    /**
     * Android Auto started projecting. Whatever the phone is showing goes to the car as audio,
     * as if the car had picked the same event: video and captions off at once, then the car's
     * audio-only item at the same position. A player already on audio (video off, as on a
     * car's item) or not playing anything is left alone.
     */
    fun onCarConnected(player: Player) {
        val now = player.nowPlaying()
        if (!handsOverOnConnect(now, player.videoTrackDisabled)) return
        handOverToCar(player)
        val mediaId = now.mediaId?.takeIf { CarMediaIds.eventNumberOf(it) != null } ?: return
        scope.launch {
            val item = runCatchingNonCancellation { resolveById(mediaId) }.getOrNull() ?: return@launch
            // The viewer may have moved on, or the car gone, while the car's item resolved.
            val current = player.nowPlaying()
            if (current.uri != now.uri || !carConnected()) return@launch
            player.playFrom(item, audioPositionMs(current))
        }
    }

    /**
     * The car's audio-only item for an [item] the app's own screen opened. With nothing to
     * resolve, a video outside the feed or a download played offline, [item] plays as it is,
     * with video already off.
     */
    private suspend fun carItemFor(item: MediaItem): MediaItem {
        if (CarMediaIds.eventNumberOf(item.mediaId) == null) return item
        return runCatchingNonCancellation { resolveById(item.mediaId) }.getOrDefault(item)
    }

    /**
     * "Play" with nothing loaded: the car's play button after the phone dropped the
     * playlist, or System UI's resumption card. Without this, Media3 has nothing to
     * play and the button does nothing.
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val mediaId = lastPlayed.mediaId
        if (!mayBrowse(controller) || mediaId == null) {
            return Futures.immediateFailedFuture(UnsupportedOperationException("Nothing to resume"))
        }
        if (isForPlayback && isForListening(controller)) handOverToCar(mediaSession.player)
        return scope.listenableFuture {
            MediaSession.MediaItemsWithStartPosition(listOf(resolveById(mediaId)), 0, C.TIME_UNSET)
        }
    }

    /**
     * A play/pause key with nothing loaded resumes the last item, like a play key.
     *
     * Media3 1.11.1 sends a play key through [onPlaybackResumption], but a play/pause key
     * straight to the player. With nothing loaded, the car's play/pause button then did
     * nothing. Every other key, and every press with something loaded, stays Media3's.
     */
    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent,
    ): Boolean {
        val player = session.player
        val mediaId = lastPlayed.mediaId
        if (!intent.isPlayPausePress() || player.mediaItemCount > 0 || mediaId == null) return false
        // Pressed again while the item resolves: one resume is enough.
        if (keyResume?.isActive == true) return true
        if (isForListening(controllerInfo)) handOverToCar(player)
        keyResume = scope.launch {
            val item = runCatchingNonCancellation { resolveById(mediaId) }.getOrNull() ?: return@launch
            // Something else may have been picked while this one resolved.
            if (player.mediaItemCount > 0) return@launch
            player.playFrom(item, startPositionMs = null)
            player.play()
        }
        return true
    }

    /**
     * A row's playable item. A download plays the rendition it stored, from disk, and
     * never touches the feed or the network ([toCarDownloadPlayback]). [downloads] decides
     * whether this viewer may still see it, so a member's download stops resuming at
     * sign-out, as a member event does when it leaves the feed.
     */
    private suspend fun resolveById(mediaId: String): MediaItem {
        CarMediaIds.downloadNumberOf(mediaId)?.let { number ->
            val download = requireNotNull(downloads.find(number)) { "Not a download this viewer may play: $mediaId" }
            return download.toCarDownloadPlayback()
        }
        val eventNumber = requireNotNull(CarMediaIds.eventNumberOf(mediaId)) { "Unknown media ID: $mediaId" }
        val event = requireNotNull(catalog.find(eventNumber)) { "No longer in the feed: $mediaId" }
        return resolveItem(event)
    }
}

/** Whether this media button intent is a play/pause key, or a headset's one button, going down. */
private fun Intent.isPlayPausePress(): Boolean {
    val key = IntentCompat.getParcelableExtra(this, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
    return key.action == KeyEvent.ACTION_DOWN &&
        (key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || key.keyCode == KeyEvent.KEYCODE_HEADSETHOOK)
}

/** [runCatching] that lets cancellation through, so a cancelled browse stays cancelled. */
internal inline fun <T> runCatchingNonCancellation(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

/**
 * Runs [block] in this scope as a [ListenableFuture], the currency of Media3 callbacks.
 * Cancelling the future cancels the work.
 */
private fun <T> CoroutineScope.listenableFuture(block: suspend () -> T): ListenableFuture<T> {
    val future = SettableFuture.create<T>()
    val job = launch {
        try {
            future.set(block())
        } catch (e: CancellationException) {
            future.cancel(false)
            throw e
        } catch (e: Exception) {
            future.setException(e)
        }
    }
    future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
    return future
}
