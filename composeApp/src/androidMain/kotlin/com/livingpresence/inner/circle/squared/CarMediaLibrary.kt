package com.livingpresence.inner.circle.squared

import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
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
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.LadderResolver
import com.livingpresence.mediakit.MediaKitConfig
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Android Auto support, as a media (audio) app.
 *
 * Android Auto runs parked *games* only; video is not a parked category there, and a
 * build that declares CAR_LAUNCHER for it is rejected at Play review. What Android Auto
 * does run is media apps, through the browse tree of an exported MediaLibraryService.
 * The car draws its own launcher icon, browse list and now-playing screen from that, and
 * sends transport controls over the same connection. So in a car the app is a concert
 * radio: the feed as a list, the audio-only rendition, controls from the dash, and no
 * live captions.
 */

/** Media IDs the car browses and plays by. */
internal object CarMediaIds {
    const val ROOT: String = "root"
    private const val EVENT_PREFIX = "event:"

    fun forEvent(eventNumber: Int): String = "$EVENT_PREFIX$eventNumber"

    fun eventNumberOf(mediaId: String): Int? =
        if (mediaId.startsWith(EVENT_PREFIX)) mediaId.removePrefix(EVENT_PREFIX).toIntOrNull() else null
}

/**
 * What the car may list: the feed the gallery last loaded, or the public concerts when
 * the process has none, as when Android Auto starts the app cold.
 *
 * It never loads the member feed itself. Whether this process is signed in is the
 * gallery's question, and [PublishedFeed] carries its answer; loading through
 * [VideoRepository] here would also overwrite the process-wide stream host.
 */
internal class CarCatalog(
    private val httpClient: HttpClient,
    private val concertsManifestUrl: () -> String = { FeedConfig.concertsManifestUrl },
    private val publishedFeed: StateFlow<List<EventInfo>> = PublishedFeed.events,
) {
    private var concerts: Pair<String, ExtraVideoCatalog>? = null
    private val lock = Mutex()

    /**
     * Emits each time the gallery publishes a different feed after collection starts:
     * sign-in, sign-out, or a refresh that changed the list. Any of these can change
     * what [events] returns, including a switch between the feed and the public concerts.
     */
    val changes: Flow<Unit> = publishedFeed.drop(1).map { }

    /**
     * The published feed, or else the public concerts. Empty when neither has anything,
     * which includes a concerts manifest that could not be fetched with no copy cached:
     * [ExtraVideoCatalog] reports that as an empty list, not as a failure.
     */
    suspend fun events(): List<EventInfo> {
        publishedFeed.value.takeIf { it.isNotEmpty() }?.let { return it }
        val manifestUrl = concertsManifestUrl()
        if (manifestUrl.isBlank()) return emptyList()
        val catalog = lock.withLock {
            concerts?.takeIf { it.first == manifestUrl }?.second
                ?: ExtraVideoCatalog(httpClient = httpClient, manifestUrl = manifestUrl)
                    .also { concerts = manifestUrl to it }
        }
        return catalog.loadExtras().asConcerts()
    }

    suspend fun find(eventNumber: Int): EventInfo? = events().firstOrNull { it.eventNumber == eventNumber }
}

/** What the car says in place of an empty list. See [nothingToListError]. */
internal const val CAR_NOTHING_TO_LIST_MESSAGE: String = "Connect to Discord on your phone to see events"

/** The label of the button under [CAR_NOTHING_TO_LIST_MESSAGE], which opens the app on the phone. */
internal const val CAR_OPEN_APP_LABEL: String = "Open on phone"

/**
 * Why the car's list is empty, said in place of Android Auto's bare "No items".
 *
 * [CarCatalog.events] comes back empty only when the gallery has published nothing and
 * there are no public concerts: a cold start signed out, say. Only signing in on the
 * phone can fill the list then, so the car says so.
 *
 * The code is [SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED] because a legacy browser
 * like Android Auto gets no error code with a list. Media3 copies this code (and only it
 * and parental control) into the platform session's PlaybackState, as a non-fatal error
 * that leaves playback alone, and Android Auto shows the message there in place of the
 * list. Media3 clears it on the browser's next successful load, which
 * [CarLibraryCallback.notifyFeedChanges] sets off by telling the car to reload when the
 * gallery publishes.
 *
 * With [openApp], the error carries a resolution action: a button that opens the app on
 * the phone. Android Auto runs a phone app's intent on the phone and has no way to show
 * its activity on the car's screen, so the button never brings video to the dash.
 */
internal fun nothingToListError(openApp: PendingIntent?): SessionError {
    val extras = Bundle()
    if (openApp != null) {
        extras.putString(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT, CAR_OPEN_APP_LABEL)
        extras.putParcelable(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT, openApp)
    }
    return SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, CAR_NOTHING_TO_LIST_MESSAGE, extras)
}

/** The browse root. Its children are the feed, played straight from the list. */
internal fun carRootItem(): MediaItem = MediaItem.Builder()
    .setMediaId(CarMediaIds.ROOT)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(APP_DISPLAY_NAME)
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
internal fun LadderMediaSourceBuilder.ItemResult.carPlaybackUri(): String =
    renditions?.firstOrNull { it.isAudioOnly }?.chunklistUri ?: mediaItemUri

/**
 * Turns a feed entry into a playable item for the car: the ladder is resolved the way
 * the player screen does it, and [carPlaybackUri] picks its audio-only rendition.
 */
internal class CarItemResolver(
    private val context: Context,
    private val httpClient: HttpClient,
) {
    suspend fun resolve(event: EventInfo): MediaItem {
        val url = event.streamUrl
        val streamEventNumber = parseEventNumber(url)
        val uri = if (streamEventNumber == null) {
            url
        } else {
            val config = MediaKitConfig.forStreamUrl(url) ?: MediaKitConfig.Default
            LadderMediaSourceBuilder(context, config)
                .resolveForEvent(streamEventNumber, LadderResolver(httpClient, config), fallbackUrl = url)
                .carPlaybackUri()
        }
        return playbackMediaItem(uri, title = event.title, mediaId = CarMediaIds.forEvent(event.eventNumber))
    }
}

/** The last feed entry played, so "play" on a car with nothing loaded resumes it. */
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
 * The library side of [PlaybackService]: what a car may browse, how it turns a media ID
 * into a stream, and what "play" does when nothing is loaded.
 *
 * The service is exported so Android Auto can bind it, which lets any installed app
 * connect. Browsing, playing by media ID and resumption are therefore limited to this
 * app and to controllers the system trusts with media control
 * ([MediaSession.ControllerInfo.isTrusted]: Android Auto and System UI among them). An
 * untrusted app learns nothing about the feed, member streams included. Plain transport controls stay open to everyone, as they already were
 * through the platform session.
 */
@UnstableApi
internal class CarLibraryCallback(
    private val appPackageName: String,
    private val scope: CoroutineScope,
    private val catalog: CarCatalog,
    private val resolveItem: suspend (EventInfo) -> MediaItem,
    private val lastPlayed: LastPlayedStore,
    /** Opens the app on the phone, from the car's empty-list message. See [nothingToListError]. */
    private val openApp: PendingIntent? = null,
    private val stopCaptions: () -> Unit = { CaptionAudioRouter.get().disable() },
) : MediaLibrarySession.Callback {

    private fun isOwnApp(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == appPackageName

    private fun mayBrowse(controller: MediaSession.ControllerInfo): Boolean =
        isOwnApp(controller) || controller.isTrusted

    /**
     * Playback someone other than the app starts is for listening: no video decode, and no
     * live captions. A caption session left on from the phone's player screen would
     * otherwise keep streaming the car's audio to the recognizer, billed per minute, with
     * no screen to show the captions on.
     */
    private fun handOverToCar(player: androidx.media3.common.Player) {
        player.disableVideo()
        stopCaptions()
    }

    /**
     * Tells each browser subscribed to the root to fetch it again whenever the
     * [catalog] changes. Runs until cancelled.
     *
     * Without this a car keeps the list it loaded when it connected. On a cold start
     * that is the public concerts, or [nothingToListError] when there are none, and
     * signing in on the phone would not reach the car until it reconnected. A browser can
     * subscribe only through [onGetItem] (Media3's default [onSubscribe] asks it), so
     * untrusted apps are never subscribed. The [mayBrowse] check here keeps the rule
     * visible where the notification goes out. The root is the only browsable node:
     * event rows are playable leaves with no children of their own.
     *
     * Each change also clears the empty-list message from the platform session. A car
     * still subscribed reloads and gets it back if the list is still empty. One that
     * disconnected while it showed would otherwise leave it in the PlaybackState until
     * a car next loaded the list, for every other reader of that state to see.
     */
    suspend fun notifyFeedChanges(session: MediaLibrarySession) {
        catalog.changes.collect {
            session.clearReplicatedLibraryError()
            session.getSubscribedControllers(CarMediaIds.ROOT)
                .filter(::mayBrowse)
                .forEach { browser ->
                    // The count is unknown without loading the list: an empty feed means
                    // fetching the concerts. The car asks for the children anyway.
                    session.notifyChildrenChanged(browser, CarMediaIds.ROOT, Int.MAX_VALUE, null)
                }
        }
    }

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
        if (parentId != CarMediaIds.ROOT) {
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        }
        return scope.listenableFuture {
            runCatchingNonCancellation { catalog.events() }.fold(
                onSuccess = { events ->
                    if (events.isEmpty()) {
                        LibraryResult.ofError(nothingToListError(openApp))
                    } else {
                        // A page past the end of a list is empty, which is not an error.
                        LibraryResult.ofItemList(events.map { it.toCarItem() }.browsePage(page, pageSize), params)
                    }
                },
                // The car shows its own "couldn't load" state for an error, where an
                // empty list would claim there is nothing to listen to.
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
        if (mediaId == CarMediaIds.ROOT) {
            return Futures.immediateFuture(LibraryResult.ofItem(carRootItem(), null))
        }
        val eventNumber = CarMediaIds.eventNumberOf(mediaId)
            ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        return scope.listenableFuture {
            runCatchingNonCancellation { catalog.find(eventNumber) }.fold(
                onSuccess = { event ->
                    event?.let { LibraryResult.ofItem(it.toCarItem(), null) }
                        ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                },
                onFailure = { LibraryResult.ofError(SessionError.ERROR_IO) },
            )
        }
    }

    /**
     * Items arrive two ways. The app's own player screen hands over a resolved URI; a
     * car hands over only a media ID from the browse list, which is resolved here.
     *
     * Only the app's own screen has a surface. An item anyone else starts is resolved to
     * the audio-only rendition ([carPlaybackUri]) and handed over with [handOverToCar].
     * The app's own items leave track selection and captions alone: the player screen
     * owns both while it is up.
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
        if (!isOwnApp(controller)) handOverToCar(mediaSession.player)
        if (!needsResolving) return Futures.immediateFuture(mediaItems)
        return scope.listenableFuture {
            mediaItems.map { item -> item.takeIf { it.localConfiguration != null } ?: resolveById(item.mediaId) }
                .toMutableList()
        }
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
        if (isForPlayback && !isOwnApp(controller)) handOverToCar(mediaSession.player)
        return scope.listenableFuture {
            MediaSession.MediaItemsWithStartPosition(listOf(resolveById(mediaId)), 0, C.TIME_UNSET)
        }
    }

    private suspend fun resolveById(mediaId: String): MediaItem {
        val eventNumber = requireNotNull(CarMediaIds.eventNumberOf(mediaId)) { "Unknown media ID: $mediaId" }
        val event = requireNotNull(catalog.find(eventNumber)) { "No longer in the feed: $mediaId" }
        return resolveItem(event)
    }
}

private fun androidx.media3.common.Player.disableVideo() {
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
        .build()
}

/** [runCatching] that lets cancellation through, so a cancelled browse stays cancelled. */
private inline fun <T> runCatchingNonCancellation(block: () -> T): Result<T> =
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
