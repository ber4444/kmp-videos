# CarPlay — Implementation Plan

> **Living document. Phases 1 to 3 are done (December 2026), checked in the Simulator only;
> 2.3 and everything from Phase 4 need an iPhone.** Each step gets checked off with a note when it lands,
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
   app in CarPlay". This touches `ios-testflight.yml`'s signing (see Phase 7).

Code for Phases 1–3 can be written and unit-tested without either. It also fixes things
iOS lacks today (lock-screen controls, playback that outlives the player screen).

## iOS state before Phase 1 (what the plan built on)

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
- AVPlayer plays the ladder from a playlist held in memory and served by an
  `AVAssetResourceLoader` (`loadMultivariantPlaylist:`; Android uses a data URI).
  `renditions.firstOrNull { it.isAudioOnly }?.chunklistUri` is the `_aac` audio-only
  chunklist, which AVPlayer can also play on its own as the car's audio tier.
- `PublishedFeed` and `List<EventInfo>.asConcerts()` are in `commonMain` (added with the
  Android Auto work), so iOS can reuse the same rule: list what the gallery last loaded,
  else the public concerts. It never loads the member feed itself.

## Phase 1 — Move playback out of composition

- [x] 1.1 `IosPlaybackEngine` (iosMain, `internal object`): `open(url)` for the player
  screen, `play(item, wantVideo)` for a car, `play()`, `pause()`, `seekTo(ms)`, `stop()`, and
  a `StateFlow<EngineState>`. It plays one stream at a time, but each stream gets an
  `IosPlayback` with an `AVPlayerBridge` of its own instead of all sharing one AVPlayer: the
  bridge remembers unfinished seeks and reloads, which must not reach the next stream.
  Everything that kept playback going in the screen moved with it (`GiveUpRecovery`,
  `LiveEdgeKeeper`, `DropoutQualityRestorer`, `SlowLinkMonitor`, the background swap).
- [x] 1.2 `PlatformPlayerScreen` (iOS) renders the engine's playback. Playback ends as the
  last screen showing it is disposed, whichever way it goes, rather than from the close
  button: navigation can also take the screen away. Zoom, slider, captions and scrub
  previews stayed in the screen. If a car starts something else, the screen closes.
- [x] 1.3 Picture in Picture belongs to `IosPlayback`, as the background swap has to ask
  whether its window is open.
- [x] 1.4 No new AVPlayer call was needed, so `AVPlayerBridge.{h,m}` didn't change.
- [x] 1.5 The framework and the Xcode project build. (CI's `ios` job links the framework and
  runs the iOS tests by now, but not the Xcode project.)

## Phase 2 — Now Playing and remote commands

- [x] 2.1 `NowPlayingPublisher` sets `MPNowPlayingInfoCenter.nowPlayingInfo` from
  `EngineState`: title, artist, artwork (the app's background picture), the live flag, and
  length, position and rate for recordings. It publishes only what the system can't count on
  by itself, not every look: `isOutdatedBy` in `NowPlaying.kt`. AVPlayer gives a live event
  no duration, so there is no growing length to publish.
- [x] 2.2 `MPRemoteCommandCenter`: play, pause, toggle, ±15 s and changing the position. The
  last three only for recordings. A live event has a DVR window, but no duration to seek on,
  and the player screen has no slider for it either.
- [ ] 2.3 Verify on any iPhone: lock screen and Control Center show the event and
  controls. This is also a user-visible iOS fix outside the car.

## Phase 3 — A Swift-facing bridge for the car

CarPlay's scene delegate is Swift (UIKit templates). It gets the feed and the engine from
Kotlin through one public object. Nothing calls it before Phase 4.

- [x] 3.1 `public object CarPlayBridge` (iosMain): `loadFeed`, `observeFeed` (for 4.6),
  `play(eventNumber, wantVideo)`, `resumeLast(wantVideo)` and `observe`, which end with
  `CarObservation.cancel()`. The rules are in `CarFeed`, on top of `CarCatalog`, which moved
  from Android to `commonMain`, so both cars list the same. Without `wantVideo` the engine
  starts on the audio-only chunklist, or with none caps the plain stream's bit rate. The
  video ladder is loaded once a player screen on the phone shows the stream.
- [x] 3.2 Unit tests: `CarFeedTest` and `NowPlayingTest` (commonTest), `CarPlaybackTest`,
  `IosPlaybackEngineTest` and `NowPlayingPublisherTest` (iosTest).
- [x] 3.3 `LastPlayedEvent` (`NSUserDefaults`) remembers the event number of whatever feed
  entry played last. `resumeLast` looks it up in the current feed, so a member event can't
  resume after sign-out. Phase 4 has to call it: with nothing loaded, the engine leaves the
  system's play command off.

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

- [ ] 7.1 `ios-testflight.yml`: sign with the manual CarPlay profile. Its
  `app-store-connect fetch-signing-files` step should be able to fetch it once the App ID
  has the capability; confirm in the first run. Bump
  no version by hand; the release tag sets it, as CLAUDE.md says.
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
