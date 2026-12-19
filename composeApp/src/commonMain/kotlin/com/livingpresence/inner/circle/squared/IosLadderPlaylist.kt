package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.LadderSynthesizer
import com.livingpresence.mediakit.ProbedRendition
import kotlin.time.Duration.Companion.seconds

/**
 * How long the iOS player waits for the ladder before it starts the plain
 * stream. Probing the siblings is a handful of small playlist requests in
 * parallel; a probe slower than this means a slow network, where starting at
 * all beats starting adaptive.
 */
internal val LADDER_WAIT = 5.seconds

/**
 * The multivariant playlist the iOS player hands AVPlayer, or null when there
 * is nothing to adapt between and the plain stream URL should play instead.
 *
 * Video tiers only. With an audio-only variant in the list, AVPlayer may drop to
 * it on a poor connection and keep playing sound over a frozen picture, and a
 * 160p picture is the better floor. Android ends up in the same place:
 * ExoPlayer ignores audio-only variants in a playlist that also lists video,
 * and only its `BackgroundAudioPolicy` switches to the audio tier, by swapping
 * the item. iOS has no such switch yet.
 *
 * Lives in common code, not `iosMain`, so `commonTest` covers it on every
 * target, CI's included.
 */
internal fun iosLadderPlaylist(renditions: List<ProbedRendition>): String? {
    val video = renditions.filter { !it.isAudioOnly }
    if (video.size < 2) return null
    return LadderSynthesizer.synthesize(video)
}
