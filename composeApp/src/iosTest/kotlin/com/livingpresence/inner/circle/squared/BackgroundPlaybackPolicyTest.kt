package com.livingpresence.inner.circle.squared

import cnames.supported.AVPlayerBridge
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVPlayerAudiovisualBackgroundPlaybackPolicyContinuesIfPossible
import platform.AVFoundation.audiovisualBackgroundPlaybackPolicy
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalForeignApi::class)
internal class BackgroundPlaybackPolicyTest {

    /** With the default policy, iOS 27 pauses the concert a second after the app leaves the screen. */
    @Test
    fun theSoundIsToldToCarryOnInTheBackground() {
        assertEquals(
            AVPlayerAudiovisualBackgroundPlaybackPolicyContinuesIfPossible,
            AVPlayerBridge().player?.audiovisualBackgroundPlaybackPolicy,
        )
    }
}
