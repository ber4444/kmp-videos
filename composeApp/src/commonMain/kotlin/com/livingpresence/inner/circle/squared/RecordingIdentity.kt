package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ExtraVideoCatalog
import com.livingpresence.mediakit.RenditionTier
import kotlin.concurrent.Volatile
import kotlin.math.abs

/*
 * Telling a new recording from an older one at the same address.
 *
 * An address doesn't identify a concert. Every public concert is published at one of the
 * same two, and members' event numbers come round again as well. Neither does the entry's
 * place in the list, which moves when the server leaves out an address with nothing on it.
 * Matched by either, a downloaded concert played in place of the next one, live or not, and
 * lent it its tick and its picture.
 *
 * What identifies a recording is its address together with its length. A finished
 * recording's playlist doesn't change any more, so its length is the same at every look,
 * to the millisecond, and another concert's is another. The playlist offers nothing better:
 * it carries no dates (EXT-X-PROGRAM-DATE-TIME), and Wowza makes up the numbers in its file
 * names afresh for every request. Titles are typed by hand, late or not at all.
 *
 * A stream that is live has no length yet. It is never what somebody has downloaded.
 *
 * One download per address: once a newer video is known to be there, the older one's
 * download is removed ([replacedBy]). The rules are the same for every feed.
 */

/**
 * The length that identifies the recording this entry plays, or null when there is nothing
 * to go by: the stream is live, or it couldn't be asked.
 */
internal val EventInfo.recordingMs: Long?
    get() = if (isLive) null else RecordingTag.lengthIn(streamUrl) ?: durationMs.takeIf { it > 0 }

/**
 * Writes a recording's length into the URL it is downloaded from, as a fragment:
 * `…/playlist.m3u8?DVR#recording=4821820`.
 *
 * The URL is the one thing both platforms keep with a download, from the request to the
 * offline gallery, so nothing else has to be stored. A fragment is never sent to a server.
 * On Android the URL is also the cache key: without the tag, downloading a new concert found
 * the older one's playlist under the same key and "downloaded" that recording again.
 */
internal object RecordingTag {
    private const val PREFIX = "#recording="

    /** [url] for the recording that is [lengthMs] long. Null, unknown, is tagged too, as 0. */
    fun mark(url: String, lengthMs: Long?): String = strip(url) + PREFIX + (lengthMs ?: 0L)

    /** [url] as the server knows it. */
    fun strip(url: String): String = url.substringBefore(PREFIX)

    /** The length [url] was tagged with, or null when it has no tag or the length wasn't known. */
    fun lengthIn(url: String): Long? =
        url.substringAfter(PREFIX, "").toLongOrNull()?.takeIf { it > 0 }
}

/** The length of the recording this download holds, or 0 when that isn't known. */
internal val EventDownloadState.recordingMs: Long
    get() = RecordingTag.lengthIn(streamUrl) ?: measuredMs

/**
 * Whether this download is, or will be, the recording of [lengthMs] at [url]. Not when
 * [lengthMs] is null: a live stream isn't, and one that couldn't be asked may not be.
 *
 * A download from before the tag has only the length measured from the media itself. That
 * media is a sibling rendition of what the feed measured, which may end a segment or so
 * earlier or later.
 */
internal fun EventDownloadState.holds(url: String, lengthMs: Long?): Boolean {
    if (lengthMs == null || !SavedDownloads.sameStream(streamUrl, url)) return false
    val tagged = RecordingTag.lengthIn(streamUrl)
    return if (tagged != null) {
        tagged == lengthMs
    } else {
        measuredMs > 0 && abs(measuredMs - lengthMs) <= SIBLING_SLACK_MS
    }
}

/**
 * The download of [event], whatever its state, or null. Look a download up by this and
 * never by [EventInfo.eventNumber]: a download keeps its number, and the feed's move on.
 */
internal fun Collection<EventDownloadState>.downloadOf(event: EventInfo): EventDownloadState? =
    filter { it.holds(event.streamUrl, event.recordingMs) || it.isListedAs(event) }
        .minWithOrNull(
            compareBy(
                { it.state != DownloadStatus.COMPLETED },
                { it.eventNumber != event.eventNumber },
                { it.eventNumber },
            ),
        )

/**
 * Whether [event] is this very download in the offline gallery ([toOfflineEvents]), which
 * is then all there is to go by when its length isn't known.
 */
private fun EventDownloadState.isListedAs(event: EventInfo): Boolean =
    event.eventNumber == eventNumber && event.streamUrl == streamUrl && !event.isLive && event.recordingMs == null

/**
 * The finished download to play for [url], or null to stream it.
 *
 * @param isListed whether [url] is a feed entry's. The offline gallery hands over a
 *   download's own URL instead, which plays that download whatever the address holds now.
 * @param lengthMs the feed entry's [recordingMs].
 */
internal fun Collection<EventDownloadState>.downloadToPlay(
    url: String,
    isListed: Boolean,
    lengthMs: Long?,
): EventDownloadState? = filter { it.state == DownloadStatus.COMPLETED && it.streamUrl.isNotEmpty() }
    .filter { if (isListed) it.holds(url, lengthMs) else it.streamUrl == url }
    .minByOrNull { it.eventNumber }

/**
 * The downloads whose video is no longer the one at its address: a newer one has been
 * published there, and [events], a feed as it was just loaded, says so. They are to be
 * removed. The same for concerts, members' events and members' extra videos.
 *
 * Removing takes a file from the viewer, so it needs proof: a *finished* recording at the
 * address, of another length. Nothing else counts:
 * - A stream that couldn't be asked, or a list that couldn't be loaded, says nothing.
 * - A stream that looks live may be a finished one whose playlist was cut off on the way,
 *   because the end is what tells the two apart. The new video can't be downloaded before it
 *   has ended either. Until then the old one stays, as itself: [downloadOf] and
 *   [downloadToPlay] never take it for the new one.
 * - A length that is only a little off may be the same video, measured differently
 *   ([REPLACED_APART_MS]). It counts once the viewer has downloaded the new one as well.
 */
internal fun Collection<EventDownloadState>.replacedBy(events: List<EventInfo>): List<EventDownloadState> =
    filter { download ->
        if (download.state == DownloadStatus.REMOVING || download.recordingMs <= 0) return@filter false
        // One stream may be listed twice, as a numbered event and in the manifest.
        val finished = events.filter { it.recordingMs != null && SavedDownloads.sameStream(it.streamUrl, download.streamUrl) }
        finished.isNotEmpty() && finished.all { new ->
            !download.holds(new.streamUrl, new.recordingMs) &&
                (isFarFrom(download, new) || any { it.state == DownloadStatus.COMPLETED && it.holds(new.streamUrl, new.recordingMs) })
        }
    }

private fun isFarFrom(download: EventDownloadState, event: EventInfo): Boolean =
    abs(download.recordingMs - (event.recordingMs ?: return false)) > REPLACED_APART_MS

/** What to download [event] from at [tier], tagged with the recording it is. */
internal fun EventInfo.taggedDownloadUrl(tier: RenditionTier): String =
    RecordingTag.mark(downloadUrl(tier), recordingMs)

/**
 * The number to keep a download of [event] under, given the downloads there are: its feed
 * number, unless that belongs to another recording. The list may have moved, or the older
 * recording at this address may still be there: see [replacedBy] for how long.
 *
 * Only a failed one gives its number up. There is nothing in it to play, and nothing in the
 * app that lists it.
 */
internal fun Map<Int, EventDownloadState>.numberForDownloading(event: EventInfo): Int {
    values.downloadOf(event)?.let { return it.eventNumber }
    val holder = this[event.eventNumber]
    if (holder == null || holder.state == DownloadStatus.FAILED) return event.eventNumber
    // In the same range, which says whose download it is (visibleIn), but clear of the feed's.
    val base = if (event.eventNumber >= FeedConfig.CONCERT_EVENT_NUMBER_BASE) {
        FeedConfig.CONCERT_EVENT_NUMBER_BASE
    } else {
        ExtraVideoCatalog.EXTRA_EVENT_NUMBER_BASE
    }
    return generateSequence(base + SPARE_NUMBERS) { it + 1 }.first { it !in this }
}

/**
 * The name the pictures of the recording of [lengthMs] at [url] are cached under. Safe as a
 * file name.
 *
 * With no length to tell the stream from the next one at its address, the name lasts only
 * [LIVE_PICTURE_MS], and the picture is taken again after that.
 */
internal fun pictureKey(url: String, lengthMs: Long?, nowMs: Long): String {
    val address = SavedDownloads.streamKey(url).hashCode().toUInt().toString(radix = 36)
    return if (lengthMs != null) "${address}_$lengthMs" else "${address}_live${nowMs / LIVE_PICTURE_MS}"
}

/** The [pictureKey] of this entry's pictures at [nowMs], the time now. */
internal fun EventInfo.pictureKey(nowMs: Long): String = pictureKey(streamUrl, recordingMs, nowMs)

/**
 * Fills in the length of a recording that couldn't be asked this time from the last time it
 * could, so that a list refreshed with no connection still finds its downloads (issue 209).
 *
 * Only for an entry that still has its title. One that has been renamed since may well be
 * the next concert.
 */
internal class KnownRecordings {
    @Volatile private var known: List<EventInfo> = emptyList()

    fun fillIn(events: List<EventInfo>): List<EventInfo> {
        val filled = events.map { event ->
            if (event.isLive || event.durationMs > 0) return@map event
            val before = known.firstOrNull { it.streamUrl == event.streamUrl && it.title == event.title }
            if (before == null) event else event.copy(durationMs = before.durationMs)
        }
        known = filled.filter { it.recordingMs != null }
        return filled
    }
}

/** How far apart two renditions of one recording may end: two segments, and some rounding. */
private const val SIBLING_SLACK_MS = 5_000L

/**
 * How different in length two recordings at one address must be for the older one's download
 * to be removed unasked. A rendition's segments are rounded one by one, which adds up over a
 * long event, and a download from before the tag is measured another way than the feed is.
 */
private const val REPLACED_APART_MS = 60_000L

/** Where download numbers that no feed entry has begin, above each feed's first number. */
private const val SPARE_NUMBERS = 100_000

/** How long a picture of a live stream is good for: less than there is between two concerts. */
private const val LIVE_PICTURE_MS = 30L * 60 * 1000
