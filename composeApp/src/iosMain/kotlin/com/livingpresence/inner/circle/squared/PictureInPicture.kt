@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.livingpresence.inner.circle.squared

import platform.AVFoundation.AVPlayerLayer
import platform.AVKit.AVPictureInPictureController
import platform.AVKit.AVPictureInPictureControllerDelegateProtocol
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.darwin.NSObject

/**
 * Picture in Picture for a player layer. It belongs to [IosPlayback], like the layer.
 *
 * **Automatic, not a button.** `canStartPictureInPictureAutomaticallyFromInline`
 * is what makes iOS behave the way Android already does: leaving the app while a
 * video plays hands it to the system, with nothing to tap. Until it was set, the
 * only way in was a manual "PiP" control in the player overlay — a control that
 * existed to compensate for this flag being unset, so it went when the flag
 * arrived.
 *
 * Background audio (`AVAudioSession(.playback)`, configured in
 * [configureBackgroundAudio]) and an `UIBackgroundModes: audio` Info.plist entry
 * are prerequisites for PiP to engage at all; both are already in place.
 *
 * **Test it on an iPad Simulator, or a device.** The iPad (A16) one, on iOS 26.5, opens
 * the window; the iPhone ones say Picture in Picture isn't supported and get null from
 * [create]. Older iPhone Simulators said it was and then never opened a window, which is
 * why [PipStartFailureLogger] exists rather than leaving a silent no-op.
 */
internal class PictureInPicture private constructor(layer: AVPlayerLayer) {
    // The controller holds its delegate *weakly*, so the logger has to be retained here.
    private val delegate = PipStartFailureLogger()
    private val controller = AVPictureInPictureController(playerLayer = layer).apply {
        canStartPictureInPictureAutomaticallyFromInline = true
        setDelegate(delegate)
    }

    // iOS opens the window by itself on the way out, but doesn't close it on the way
    // back: the viewer returned to an empty player with the concert still in a corner.
    private val returning = NSNotificationCenter.defaultCenter.addObserverForName(
        name = UIApplicationDidBecomeActiveNotification,
        `object` = null,
        queue = NSOperationQueue.mainQueue,
    ) { _ ->
        if (isActive()) controller.stopPictureInPicture()
    }

    fun isActive(): Boolean = controller.isPictureInPictureActive()

    fun release() {
        NSNotificationCenter.defaultCenter.removeObserver(returning)
    }

    companion object {
        /** Null where Picture in Picture isn't supported. */
        fun create(layer: AVPlayerLayer): PictureInPicture? =
            if (AVPictureInPictureController.isPictureInPictureSupported()) PictureInPicture(layer) else null
    }
}

/**
 * Reports why PiP refused to start.
 *
 * Without a delegate, `startPictureInPicture` and the automatic path both fail
 * silently: no window appears and nothing says why, which is indistinguishable
 * from the feature not being wired up at all. That ambiguity cost a debugging
 * session — the Simulator's unsupported-but-reported-supported behaviour looks
 * exactly like a real bug — so the failure is now on the console.
 *
 * **A class, not an `object`.** As a singleton this crashed Kotlin/Native's code
 * generator outright — `NativeCodeGeneratorException` in `$init_global()` — while
 * still compiling clean, so the break only appeared when the framework was
 * *linked*. Compiling an iOS change is not evidence that it builds.
 */
private class PipStartFailureLogger : NSObject(), AVPictureInPictureControllerDelegateProtocol {

    override fun pictureInPictureController(
        pictureInPictureController: AVPictureInPictureController,
        failedToStartPictureInPictureWithError: NSError,
    ) {
        println(
            "PiP failed to start: ${failedToStartPictureInPictureWithError.localizedDescription} " +
                "(domain=${failedToStartPictureInPictureWithError.domain}, " +
                "code=${failedToStartPictureInPictureWithError.code})",
        )
    }
}
