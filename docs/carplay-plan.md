# CarPlay — Implementation Plan

> **Living document, not started.** Each step gets checked off with a note when it lands,
> so another session can resume. Read "Blockers" first: nothing in Phase 4 onward can be
> run without a physical iPhone and an approved entitlement.

## Context / why

Android Auto runs no parked video apps (games only), so on Android the app is in the car
as an **audio** app: an exported `MediaLibraryService` browse tree (`CarLibraryCallback`)
that plays the ladder's audio-only tier. See `README.md` and `CLAUDE.md`.

CarPlay is more permissive. Apple's current docs (checked December 2026):

- The **CarPlay audio** app type "plays audio-only content or video and audio together",
  and names "live-streaming media" and "video" among its uses. One entitlement,
  `com.apple.developer.carplay-audio`, covers both. From iOS 26.3 it can't be combined
  with any other CarPlay entitlement; this app needs no other.
- iOS 26.4 added `CPPlaybackConfiguration` / `CPPlayableItem`. A list row can carry a
  playback configuration whose `preferredPresentation` is `.video` ("display the system
  video player automatically if it's available and supported"), `.audio` (the shared Now
  Playing screen) or `.none` (the app handles it), plus a `playbackAction`
  (`.play`/`.pause`/`.replay`/`.none`) and `elapsedTime`/`duration` for a progress bar.
- `CPSessionConfiguration.supportsVideoPlayback` (iOS 26.4) says whether the vehicle can
  show video at all. It does not change during a session, but "the vehicle might play
  only the audio portion of a video while it's in motion". The system enforces the
  parked-only rule, not the app.
- CarPlay apps are built only from templates (`CPListTemplate`, `CPTabBarTemplate`,
  `CPNowPlayingTemplate`, …). There is no custom UI, so the Compose player screen,
  captions overlay, quality menu and scrub preview don't exist in the car.

So the target experience is: Live / Recordings / Concerts lists in the car. A row plays
**video in the system player when parked** on a vehicle that supports it, and audio
through Now Playing otherwise. Play/pause/seek come from the dash and steering wheel.

## Blockers (before writing code that can be tested)

1. **A physical iPhone.** Apple: "In iOS 27 and later, CarPlay development requires an
   iPhone connected to your Mac and the CarPlay Simulator app." CarPlay Simulator is a
   Mac app (Xcode's Device Hub ▸ Device ▸ CarPlay Simulator, or the standalone app from
   *Additional Tools for Xcode*). It renders the head unit while the app runs **on the
   connected iPhone**. Xcode's iOS Simulator is not a substitute for iOS 27+. Apple also
   recommends a final check in a real car or a wireless-CarPlay aftermarket head unit.
   For video, the CarPlay Simulator configuration has to be one "that supports video
   playback", or the app doesn't appear.
2. **The CarPlay audio entitlement.** Request it at developer.apple.com/carplay
   (organization info, app type "Audio", terms). Apple reviews it by hand. Until it's
   granted, iOS won't install the app into CarPlay at all. Request it first: it has
   lead time and needs no code.
3. **Manual signing.** CarPlay needs a manually specified provisioning profile from an
   App ID with the CarPlay capability. With automatic signing, "iOS doesn't install the
   app in CarPlay". This touches `codemagic.yaml`'s `ios-release` signing (see Phase 7).

Code for Phases 1–3 can be written and unit-tested without either. It also fixes things
iOS lacks today (lock-screen controls, playback that outlives the player screen).

## Current iOS state (what the plan builds on)

- `iosApp/ics_ios/ICSApp.swift` is a SwiftUI `App` with one `WindowGroup` that hosts
  `MainViewControllerKt.mainViewController()`. `project.yml` sets
  `UIApplicationSupportsMultipleScenes: false` and `UIBackgroundModes: [audio]`.
  Deployment target 16.0.
- Playback lives **inside composition**: `PlatformPlayerScreen` in
  `composeApp/src/iosMain/.../Platform.ios.kt` creates and drives AVPlayer through the
  `AVPlayerBridge` cinterop wrapper. Close the screen and playback ends. Android moved
  the player into `PlaybackService` for exactly this reason.
- Nothing uses `MPNowPlayingInfoCenter` or `MPRemoteCommandCenter`. No lock-screen or
  Control Center transport controls exist, and CarPlay's Now Playing screen reads both.
- AVPlayer plays the ladder's video tiers from a playlist held in memory and served by an
  `AVAssetResourceLoader` (`loadMultivariantPlaylist:`; Android uses a data URI). That
  playlist leaves the audio-only tier out, and `renditions.firstOrNull { it.isAudioOnly }?.chunklistUri`
  is the `_aac` audio-only chunklist, which AVPlayer can play directly as the car's audio tier.
- `PublishedFeed` and `List<EventInfo>.asConcerts()` are in `commonMain` (added with the
  Android Auto work), so iOS can reuse the same rule: list what the gallery last loaded,
  else the public concerts. It never loads the member feed itself.

## Phase 1 — Move playback out of composition

- [ ] 1.1 Add `IosPlaybackEngine` (iosMain, `internal object`). It owns one AVPlayer via
  `AVPlayerBridge`, the current item, and the `AVAudioSession(.playback)` activation now
  done by the screen. API: `play(item: CarItem)`, `pause()`, `resume()`, `seek(ms)`,
  `stop()`, plus a `StateFlow<EngineState>` (item, isPlaying, position, duration,
  isLive, error).
- [ ] 1.2 `PlatformPlayerScreen` (iOS) renders the engine's player instead of creating
  one. "Close" calls `engine.stop()`, the counterpart of Android's
  `stop()+clearMediaItems()`. Backgrounding keeps playing.
- [ ] 1.3 PiP keeps working: the `AVPictureInPictureController` binds to the engine's
  player layer.
- [ ] 1.4 Any new AVPlayer call (`currentItem`, `replaceCurrentItem`, `rate`) goes
  through `composeApp/native/avplayer/cinterop/AVPlayerBridge.{h,m}`, per CLAUDE.md:
  cinterop doesn't merge AVPlayer's category methods.
- [ ] 1.5 Build `:composeApp:linkDebugFrameworkIosSimulatorArm64` and the Xcode project
  locally. CI compiles no Kotlin/Native.

## Phase 2 — Now Playing and remote commands

- [ ] 2.1 `NowPlayingPublisher` (iosMain, `platform.MediaPlayer`) sets
  `MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo` from `EngineState`: title,
  artist "Apollo Videos", artwork, `MPNowPlayingInfoPropertyIsLiveStream`,
  elapsed/duration/rate for recordings. A live nDVR window grows, so update the duration
  on every tick rather than once.
- [ ] 2.2 `MPRemoteCommandCenter`: play, pause, togglePlayPause, skipForward/Backward,
  and changePlaybackPosition for recordings. Disable seeking for live without DVR.
- [ ] 2.3 Verify on any iPhone: lock screen and Control Center show the event and
  controls. This is also a user-visible iOS fix outside the car.

## Phase 3 — A Swift-facing bridge for the car

CarPlay's scene delegate is Swift (UIKit templates). It needs the feed and the engine
from Kotlin. Per CLAUDE.md, public `:composeApp` API exists only for host entry points,
with explicit return types. This is one.

- [ ] 3.1 `public object CarPlayBridge` (iosMain):
  - `fun loadFeed(onResult: (List<CarFeedRow>) -> Unit, onError: (String) -> Unit)`
    uses `PublishedFeed.events.value`, or the public concerts via `ExtraVideoCatalog` +
    `asConcerts()` when empty. Same rule and reasons as Android's `CarCatalog`: never
    call `VideoRepository.loadEvents` (it writes the process-wide stream host).
  - `fun play(eventNumber: Int, wantVideo: Boolean)` resolves the row's stream. With
    `wantVideo = false`, play the ladder's audio-only chunklist when there is one, else
    the plain URL with `AVPlayerItem.preferredPeakBitRate` set low.
  - `fun observe(onChange: (CarNowPlaying) -> Unit): Cancellable` for row progress.
  - `public class CarFeedRow(val eventNumber: Int, val title: String, val isLive:
    Boolean, val durationMs: Long)` and `CarNowPlaying` are plain classes, so the
    Objective-C header stays simple.
- [ ] 3.2 Unit tests in `commonTest`/`iosTest` for the published-vs-concerts choice and
  the audio-tier choice. `PublishedFeed` is a process global, so clear it in teardown,
  as `CarMediaLibraryTest` does.
- [ ] 3.3 Remember the last played row (`NSUserDefaults`) so "play" with nothing loaded
  resumes it, the counterpart of `LastPlayedStore`. Resolve it against the current feed,
  so a member event can't resume after sign-out.

## Phase 4 — The CarPlay scene (needs the entitlement and an iPhone to run)

- [ ] 4.1 `project.yml`: set `UIApplicationSupportsMultipleScenes: true`, and add
  `UISceneConfigurations` with a `CPTemplateApplicationSceneSessionRoleApplication`
  entry whose delegate class is `$(PRODUCT_MODULE_NAME).CarPlaySceneDelegate`. Keep the
  SwiftUI `WindowGroup` as the phone scene. Never hand-edit `Info.plist`; regenerate
  with `xcodegen`.
- [ ] 4.2 Entitlements file (`iosApp/ics_ios/ICSApp.entitlements`, referenced from
  `project.yml`) with `com.apple.developer.carplay-audio = true`. Switch the target to
  manual signing with the CarPlay profile.
- [ ] 4.3 `iosApp/ics_ios/CarPlaySceneDelegate.swift`
  (`CPTemplateApplicationSceneDelegate`):
  - `didConnect`: keep the `CPInterfaceController`, create a `CPSessionConfiguration`,
    and set a `CPTabBarTemplate` root with **Live**, **Recordings**, **Concerts** (a
    `CPListTemplate` each; omit empty tabs).
  - `didDisconnect`: drop references. Don't stop playback; the phone may continue.
- [ ] 4.4 Rows: `CPListItem(text: title, detailText: "Live" / duration)`. On iOS 26.4+:
  ```swift
  if #available(iOS 26.4, *) {
      let video = sessionConfiguration.supportsVideoPlayback
      item.playbackConfiguration = CPPlaybackConfiguration(
          preferredPresentation: video ? .video : .audio,
          playbackAction: .play,
          elapsedTime: elapsed, duration: duration)  // live: no duration
  }
  item.handler = { _, done in CarPlayBridge.shared.play(eventNumber: n, wantVideo: video); done() }
  ```
  Below 26.4: the handler plays audio and pushes `CPNowPlayingTemplate.shared`.
- [ ] 4.5 `CPNowPlayingTemplate.shared`: turn off the playback-rate and "Up Next"
  buttons (one item at a time). Add a `CPNowPlayingImageButton` for "Jump to
  live" on a live event if worthwhile.
- [ ] 4.6 Refresh: re-load the feed on connect and when `PublishedFeed` changes (sign-in
  or sign-out on the phone), and call `updateSections` on the lists.
- [ ] 4.7 Error and empty states: a `CPListTemplate` with `emptyViewTitleVariants`
  ("Nothing live right now") rather than an empty screen, and a `CPAlertTemplate` with a
  retry when the feed fails.

## Phase 5 — Video in the car (verify before relying on it)

The docs say `.video` shows "the system video player". They don't say how that player
gets the app's frames, and this is the main unknown in the plan.

- [ ] 5.1 Spike in CarPlay Simulator with a video-capable configuration: select a row
  with `.video`, and observe whether the system player takes the engine's AVPlayer
  (likely through the Now Playing session) or needs something else (for example an
  `MPNowPlayingSession` built with the engine's player). Write the finding here.
- [ ] 5.2 While parked, play the full ladder. When the vehicle shows audio only (in
  motion), drop to the audio tier to save the ~1 Mbps the muxed video would cost, like
  Android's `BackgroundAudioPolicy`. If no API reports that state, keep video and let the
  system hide it. Note which it is.
- [ ] 5.3 No captions in the car. Templates can't show them, and the Soniox session
  costs money per viewer. Don't start the caption pipeline for car-initiated playback.

## Phase 6 — Testing matrix (CarPlay Simulator + iPhone)

| Case | Expect |
| --- | --- |
| Cold launch from the car, not signed in | Concerts tab only; plays |
| Signed in on the phone, then connect | Live/Recordings show the member feed |
| Sign out on the phone while connected | Member tabs disappear; resume can't play a member event |
| Video-capable configuration, parked | Row opens the system video player |
| Non-video configuration | Row opens Now Playing; audio only |
| Steering-wheel / dash play-pause, ±15 s | Engine responds; lock screen agrees |
| Disconnect mid-playback | Phone keeps playing; reconnect shows Now Playing |
| Display sizes and resolutions (simulator window controls) | Lists readable; no truncation that hides titles |
| Network loss | Alert with retry, not a blank list |

## Phase 7 — Release

- [ ] 7.1 Codemagic `ios-release`: sign with the manual CarPlay profile. Codemagic's App
  Store Connect integration should be able to fetch it once the App ID has the
  capability; confirm in the first run. Bump
  only `MARKETING_VERSION`, as CLAUDE.md says.
- [ ] 7.2 App Review notes (`docs/testflight-review-notes.md`): how to reach content
  without a Discord account (the public concerts), and that video in CarPlay relies on
  the system player and the vehicle's parked state.
- [ ] 7.3 Privacy policy: no new data leaves the device (CarPlay is local to the
  iPhone), so `docs/privacy/` shouldn't need a change. Re-check if anything ends up
  sending identifiers.

## Out of scope

- **Tesla.** No public SDK or simulator for in-car apps. Skipped.
- **CarPlay Ultra / instrument-cluster widgets.** Not needed for an audio/video app.
- **Live Activities in CarPlay.** Possible later for "event is live now", but it's its
  own feature.
