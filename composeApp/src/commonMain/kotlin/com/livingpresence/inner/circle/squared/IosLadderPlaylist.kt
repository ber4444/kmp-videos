package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.LadderSynthesizer
import com.livingpresence.mediakit.ProbedRendition
import kotlin.time.Duration.Companion.seconds

/**
 * How long the iOS player waits for the ladder before it starts the plain
 * stream. Probing the siblings is a handful of small playlist requests in
 * parallel; a probe slower than this means a slow network, where starting at
 * all beats starting adaptive. Longer than [com.livingpresence.mediakit.LadderResolver]
 * itself waits for a tier for a slow link, so that what it finds is not thrown away.
 */
internal val LADDER_WAIT = 9.seconds

/**
 * The multivariant playlist the iOS player hands AVPlayer, or null when there
 * is nothing to adapt between and the plain stream URL should play instead.
 *
 * The audio-only tier has to be in the list. When a segment arrives slower than
 * it plays, AVPlayer drops that variant for a while and tries another. On a
 * 400 kbps link, which barely carries 160p, a ladder of video tiers alone ran out
 * of variants that way: playback froze on 720p, retrying one segment, until the
 * link recovered. With the audio tier it keeps the sound going and returns to
 * video by itself. Android has no such floor: ExoPlayer ignores audio-only
 * variants in a playlist that also lists video.
 *
 * Lives in common code, not `iosMain`, so `commonTest` covers it on every
 * target, CI's included.
 */
internal fun iosLadderPlaylist(renditions: List<ProbedRendition>): String? =
    if (renditions.size < 2) null else LadderSynthesizer.synthesize(renditions)

/**
 * Whether AVPlayer's access log puts it on the ladder's audio-only tier.
 * [indicatedBitrate] is the `BANDWIDTH` the playlist declares for the variant, and
 * is 0 or less while AVPlayer doesn't know it yet.
 */
internal fun isAudioOnlyBitrate(indicatedBitrate: Double, renditions: List<ProbedRendition>?): Boolean {
    val lowestVideo = renditions?.filter { !it.isAudioOnly }?.minOfOrNull { it.bandwidthBitsPerSecond } ?: return false
    return indicatedBitrate > 0 && indicatedBitrate < lowestVideo
}
