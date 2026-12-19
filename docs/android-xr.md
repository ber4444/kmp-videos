# Android XR

The player has a spatial layout for Android XR, built with Jetpack Compose for XR
(`androidx.xr.compose`). It lives in
`composeApp/src/androidMain/.../XrPlayerLayout.kt`, and
`Platform.android.kt` switches to it only while
`LocalSpatialCapabilities.current.isSpatialUiEnabled` is true, which happens
only in Full Space on an XR device. Phones, tablets, Android Auto and XR's Home
Space all keep the flat layout, unchanged.

In Full Space:

- **Video** plays in a `SpatialPanel` that opens at 1280 dp wide with the
  video's aspect ratio (a portrait video opens narrower, capped at 800 dp tall).
  The viewer can move and resize it; the picture letterboxes inside it rather
  than stretching.
- **Controls** are the same `PlayerControlsOverlay` the flat player uses, in an
  `Orbiter` anchored under the video panel and as wide as it. Nothing covers the
  picture, so they stay up instead of auto-hiding. The scrub preview draws on
  the video panel itself, just above the slider's thumb.
- **Live captions** get a `SpatialPanel` of their own beside the video while
  captions are on, showing a longer rolling transcript than the three-line
  overlay. Turning captions off removes the panel. The two panels have to fit
  the content box Android XR recommends for the viewer's field of view
  (`recommendedContentBoxInFullSpace`), so with captions on the video panel
  opens narrower: 964 dp in the emulator, whose box is 1384 dp wide. Otherwise
  the caption panel got only what the video left of the box.
- **Home Space / Full Space** switches with a button in the controls' top bar,
  through the XR session's `scene.requestFullSpace()` and `requestHomeSpace()`.
  The button only appears where an XR session exists.

Every `SpatialPanel` and `Orbiter` draws into a window of its own, and the
library leaves releasing that window to the garbage collector. As of
`androidx.xr.compose` 1.1.0-alpha01 it also never disposes a panel's content when
the panel goes, so an Orbiter declared in that content holds on to its own window
and to the panel, and neither is ever collected. The player opens its panels
through `ReleasingSpatialPanel` and `ReleasingOrbiter` instead, which take the
content out of the window as they leave (`SpatialContentHost`). The content stops
at once; the empty window goes at the next garbage collection. To check for a
leak, open and close the player in Full Space a few times, force a collection
(`adb root`, then `adb shell kill -10 <pid>`) and compare `ViewRootImpl` in
`adb shell dumpsys meminfo <package>` before and after. With the player closed it
should be 1.

Playback itself doesn't change: the same `PlaybackService` owns the player, and
captions, downloads and background audio behave as on a phone.

The XR libraries cost every install, not just headsets: Jetpack SceneCore and
the XR runtime ship about 7.8 MB of native code per ABI (stored uncompressed),
and they bring the ARCore SDK's install activity and a package query for
`com.google.ar.core` into the merged manifest. All of their manifest entries are
`required="false"`, they add no permissions, and no XR session is created on a
device without the `android.software.xr.api.spatial` feature.

To try it, create an Android XR headset device in Android Studio's Device
Manager (Android Emulator 35.6.7 or later), or from the command line:

```bash
sdkmanager "system-images;android-34;google-xr;arm64-v8a"
avdmanager create avd -n XR_Headset -k "system-images;android-34;google-xr;arm64-v8a" -d xr_headset_device
```

Then install a build, open a video and press *Full Space*. A Play release would
also need the Android XR form factor opted in on the Play Console.
