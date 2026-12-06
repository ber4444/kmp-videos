# Google Cast — Implementation Plan

> **Living document. Phase 1 code builds and its unit tests pass, but it has never run on
> a device.** It was written in a session with no Android SDK (dl.google.com was not
> reachable), and a later session fixed its one compile error. Check each step off with a
> note when it is verified, so another session can resume. Read "Open questions" before
> relying on any of it.

## Context / why

An Android TV app is not on the table yet. Google's TV quality checklist would reject the
current build on four counts:

- no `LEANBACK_LAUNCHER` entry or banner;
- no D-pad handling (the player shows its controls only on a tap);
- Discord sign-in opens a browser, which TV-WB forbids;
- playback carries on after leaving the app, which TV-NP forbids for video.

Compose for TV (`androidx.tv:tv-material` 1.1.0) would help only with the D-pad, and it
brings an Android-only theme that the `commonMain` UI can't share.

Cast reaches the same screens (Chromecast, Google TV, TVs with Cast built in) with no TV
app and no TV review. Sign-in stays on the phone, and the TV plays the stream itself. It
fits the existing architecture: `PlaybackService` already owns the ExoPlayer and the
media session, and Media3's `CastPlayer` wraps exactly that.

Reference: Google's Media3 Cast skill (`github.com/android/skills`,
`media/media3-cast-integration`) and the Media3 Cast guide on developer.android.com
(`create-castplayer`, `customize-castoptions`), Media3 1.11.1.

## Design

- **Session player.** `CastSupport.sessionPlayer` wraps the service's ExoPlayer:
  `CastPlayer.Builder(context).setLocalPlayer(exoPlayer).setRemotePlayer(remote)`. The
  media session takes the `CastPlayer`, so the player screen, the media notification and
  the car all follow playback to the TV without knowing where it is. If any of it throws
  (no Google Play services, for example), the session keeps the plain ExoPlayer and the
  Cast button isn't shown.
- **Receiver.** Google's Default Media Receiver (`Cast.initialize()` with
  `CastParams.DEFAULT`). There is no receiver app to register or host.
- **What the TV plays.** The feed entry's stream URL. What the phone plays can't go to a
  TV: the synthesized ladder is a `data:` URI built on the phone, and a car plays the
  `_aac` chunklist. Every item the app builds carries the stream URL in
  `MediaItem.RequestMetadata.mediaUri` (`playbackMediaItem(castUri = …)`), and
  `CastStreamConverter` swaps it in before the default converter builds the
  `MediaQueueItem`. The TV gets only the renditions the server advertises, with no
  sibling ladder.
- **Where Cast starts.** In `PlaybackService.onCreate`, not `Application.onCreate` as
  Google's guide suggests. Everything that needs Cast comes after the service: the Cast
  button is drawn only once the player screen's controller connects, and the output
  switcher exists only while the service plays. This also keeps `:composeApp` from adding
  public API for `:androidApp`.
- **The phone while casting** (`DeviceInfo.playbackType == PLAYBACK_TYPE_REMOTE`):
  - The video surface is replaced by "Playing on <device>" (the Cast session's
    `CastDevice.friendlyName`, or "your Cast device"). The surface is composed
    again on return, which rebinds it to the local player.
  - Captions are unavailable. The recognizer hears the audio this device decodes, and the
    TV decodes its own. The stored caption choice comes back when playback returns.
  - Auto-PiP is off (`PipController.setPlaying(false)`), so there's no empty PiP window.
  - Pinch-zoom and the first-frame spinner are off.
  - `BackgroundAudioPolicy` treats casting as visible video, so it never trims the TV's
    stream.
  - Controls stay up while the device picker is open.
- **Close and Back stop the TV too**, matching the existing rule that leaving the player
  ends playback.
- **Manifest.** `androidx.mediarouter.media.MediaTransferReceiver` lets the notification's
  output switcher cast on API 36 and older. On API 37 and later, `Cast.initialize()`
  handles that itself.

## Open questions (verify before relying on Phase 1)

1. **Does it compile?** Settled on 6 December 2026: yes, after one fix. The first build
   failed because `DeviceInfo` has no `routingControllerName` in Media3 1.11.1, only a
   `routingControllerId`. `remoteDeviceName()` now reads the name from the Cast session.
   The risk this question was written for didn't happen: `CastStreamConverter` returns
   `com.google.android.gms.cast.MediaQueueItem`, and that compiles with `media3-cast` as
   the only Cast dependency, because it brings `play-services-cast-framework` (22.3.1) onto
   the compile classpath.
2. **CORS on the member streams.** The receiver is a web app on the TV that fetches the
   HLS itself, and Google's Cast docs require CORS headers for adaptive streams. This
   session could not open those docs to re-check, so confirm it there. The concert relay
   already answers with `Access-Control-Allow-Origin: *` (`ConcertRelay.allowAnyOrigin`).
   Member streams come straight from Wowza. Check its headers on the master playlist, the
   chunklists and the segments. The web build plays these streams, but Wowza may allow
   only the web app's origin.
3. **Android 17 local-network access.** The app targets API 37. Check on an Android 17
   device whether Cast discovery or the connection needs a new permission, or whether
   Google Play services does it without one.
4. **R8.** Smoke-test the minified release build. `Cast.initialize()` avoids a manifest
   `OptionsProvider`, so there should be no reflective class to keep, but this hasn't been
   tried.
5. **Remote-to-local on disconnect.** `CastParams.Builder.setRemoteToLocalEnabled` exists,
   but its default isn't documented on the pages read. See what happens when the TV
   disconnects (does playback resume on the phone?) and set it explicitly if needed.
6. **Play Console Data safety.** The Google Cast SDK comes in through Play services.
   Check Google's SDK data disclosure and update the Data safety form if it asks for
   anything.

## Assumptions made without a build

Smaller guesses in the Phase 1 code. Each one is cheap to check once it builds:

- **Player UI.** The app keeps its own `PlayerSurface`-based player screen. Google's Cast
  skill prefers Media3's Material 3 `Player` composable and says not to use
  `PlayerSurface` for a custom UI. In its place, the surface is composed only while
  playback is local, so a return from the TV composes it fresh and rebinds it. If video
  comes back black after a cast, this is the first suspect.
- **Release.** `PlaybackService.onDestroy` releases `session.player`, which is now the
  `CastPlayer`. That assumes `CastPlayer.release()` also releases the ExoPlayer it wraps.
  If it doesn't, keep a reference to the ExoPlayer and release it too.
- **Picker state.** `CastButton` keys a `LaunchedEffect` on
  `MediaRouteButtonState.isPickerVisible`, which assumes it is Compose snapshot state. If
  it isn't, the controls can auto-hide while the device picker is open.
- **Device name.** `remoteDeviceName()` reads `CastContext.getSharedInstance()`'s current
  session, which assumes Media3's `Cast.initialize()` sets up the shared `CastContext`. If
  it doesn't, the casting card reads "Playing on your Cast device".
- **`MediaTransferReceiver`.** The manifest comment says MediaRouter only checks that the
  receiver is declared and that it receives nothing. That was written from memory.
- **The receiver and Wowza HLS.** Untested: how the Default Media Receiver plays Wowza's
  HLS (MPEG-TS segments), and whether it handles the live nDVR window (seeking, a growing
  duration).
- **The car while casting.** `CarLibraryCallback.handOverToCar` disables video on the
  session player. While casting that should be a no-op: `RemoteCastPlayer` has no track
  selector by default, so it doesn't support setting track selection parameters.
- **Lint.** New code marks Media3's unstable API with `@UnstableApi` or
  `@androidx.annotation.OptIn(UnstableApi::class)`, as the rest of `androidMain` does.
  Lint has not been run.

## Phase 1 — Cast from the player and the notification (builds, not run on a device)

- [x] `gradle/libs.versions.toml`, `composeApp/build.gradle.kts`: `media3-cast` on the
      shared `media3` version ref. Resolves and builds (6 December 2026).
- [ ] `CastSupport.kt` (new):
      - `CastSupport.sessionPlayer` and `isAvailable`;
      - `CastStreamConverter` and `MediaItem.forCast()`;
      - `rememberDeviceInfo`, `DeviceInfo.isRemote` and `remoteDeviceName()`;
      - `CastButton` (Media3's `MediaRouteButton`, tinted white, reports the picker
        state) and `CastingCard`.
- [ ] `PlaybackService.kt`: the session uses `CastSupport.sessionPlayer`, and the
      last-played listener moves to the session player.
- [ ] `PlaybackConnection.kt`: `playbackMediaItem(…, castUri)` sets
      `RequestMetadata.mediaUri`. The player screen's overload passes the feed entry's
      URL.
- [ ] `CarMediaLibrary.kt`: car items carry the stream URL too.
- [ ] `Platform.android.kt`: the Cast button in the top bar, plus the remote-playback
      behaviour listed under Design.
- [ ] `AndroidManifest.xml`: `MediaTransferReceiver`.
- [x] `CastSupportTest` (Robolectric, 4 tests), all passing locally (6 December 2026):
      - a ladder is cast as its stream URL, with metadata kept;
      - a car's audio-only item is cast with video;
      - an item with no stream URL is cast as it is;
      - nothing sent to the receiver contains `data:`.
- [ ] Privacy policy: a Google Cast row, a line under "Your choices", the Google policy
      link, and the effective date set to 5 December 2026. README and CLAUDE.md notes.

## Phase 2 — Verify (needs a desktop and a Cast device)

1. CI on the draft PR: `assembleDebug`, `:composeApp:testAndroidHostTest`,
   `:mediakit:apiCheck` (which should be unchanged, since `:mediakit` isn't touched).
2. Locally:
   - `./gradlew :composeApp:testAndroidHostTest --tests '*CastSupportTest*'` (done
     6 December 2026, with `assembleDebug`: both pass);
   - `./gradlew :androidApp:bundleRelease`, then install the minified build;
   - check that the merged manifest has `MediaTransferReceiver` and no unexpected new
     permissions from the Cast framework. If there are new permissions, list them in the
     privacy policy's "Permissions" section.
3. On a phone on the same Wi-Fi as a Chromecast or Google TV. A Google TV emulator can't
   stand in for the TV. Senders find Cast devices by mDNS on the LAN, and an emulator sits
   behind its own NAT. A phone emulator didn't find the Google TV emulator's receiver even
   with the emulators' Wi-Fi linked (`-wifi-server-port`; see
   github.com/kaeawc/auto-mobile/issues/18792).
   - [ ] The Cast button appears in the player's top bar, and the picker lists the device.
   - [ ] A member live event, a member recording, a concert and a manifest extra each
         play on the TV. A member stream that fails while a concert works points at
         Wowza CORS (open question 2).
   - [ ] Position carries over in both directions. Pause, play and seek work from the
         phone and from the TV remote. Jump to live works on a live event.
   - [ ] The phone shows "Playing on <device>". It shows no caption menu while casting,
         and captions come back in the stored language after disconnecting.
   - [ ] Leaving the app while casting doesn't enter PiP. The notification's controls
         drive the TV, including with the phone locked.
   - [ ] The output switcher in the notification casts on an API ≤36 phone and on an
         API 37 phone.
   - [ ] Close and Back stop the TV.
   - [ ] Disconnecting from the TV (from the picker, or by switching the TV off): note
         what happens and settle open question 5.
   - [ ] On an emulator image without Google Play services, the app plays locally and
         shows no Cast button.
   - [ ] On an Android 17 device, settle open question 3.

## Phase 3 — Reconcile with #119

ber4444/kmp-videos#119 swaps to the `_aac` chunklist while the player screen is hidden,
and both PRs change the `BackgroundAudioPolicy` call in `Platform.android.kt`. Whichever
lands second:

- keeps passing `isVideoVisible = … || isRemote`, so the swap never happens while
  casting;
- makes sure the swapped-in audio item still carries `castUri`, so a cast started from
  the notification while the screen is hidden sends the TV video.

Add a test for the second point in `BackgroundAudioPolicyTest`.

## Phase 4 — Later, if wanted

- **ABR on the TV:** have `:server` serve the synthesized multivariant playlist, so the
  receiver gets the whole ladder. That changes what `:server` sees for member videos,
  which today don't pass through it, so update the privacy policy too.
- **Cast button outside the player:** for example over the gallery. Google's Cast design
  checklist asks for the Cast icon in more places than the player; review it before a
  wide release.
- **Keep casting after Close,** with an in-app mini controller instead of stopping the TV.
- **iOS:** AirPlay through `AVPlayer` (`allowsExternalPlayback`, `AVRoutePickerView`).
  New AVPlayer calls go through `AVPlayerBridge.{h,m}` (see CLAUDE.md).
- **Web:** the Remote Playback API, or the Cast Web Sender SDK.
- **Android TV app:** revisit when the D-pad, sign-in and pause-on-leave work above is
  worth doing. It is not needed for Cast. These notes come from Google's TV quality
  checklist and TV distribution pages, as read in December 2026:
  - **Manifest:**
    - an activity with `MAIN` + `LEANBACK_LAUNCHER` (TV-ML);
    - `android:banner`, a 320×180 xhdpi image with the app name in it (TV-LB);
    - `uses-feature` for `android.software.leanback` and `android.hardware.touchscreen`,
      both `required="false"`, so phones still get the same build.
  - **Quality items** that matter for this app:
    - D-pad navigation (TV-DP);
    - center pauses and left/right seek in the player (TV-PC);
    - `KEYCODE_MEDIA_PLAY_PAUSE` toggles playback (TV-PP);
    - Back leads to the home screen (TV-DB);
    - no web browser launch (TV-WB). Discord sign-in would be hidden on TV, or done on a
      phone through a QR code and a `:server` hand-off;
    - video pauses when the user leaves the app (TV-NP), so the phone's background audio
      and PiP have to be off on TV;
    - test login credentials in Play Console if sign-in is required (TV-G5).
  - **Compose for TV:** `androidx.tv:tv-material` 1.1.0 adds focus-styled cards and
    buttons. Its lazy layouts are deprecated in favour of the standard `LazyRow` and
    `LazyVerticalGrid`, which already move focus with the D-pad. So a focus style in the
    shared UI may be enough, without a second, TV-only UI.
  - **Play Console:**
    - add the Android TV form factor (Setup ▸ Advanced settings ▸ Form factors);
    - the listing needs at least one TV screenshot, a TV banner, and "Android TV" in the
      description;
    - TV releases go through a separate TV review.

## Out of scope

A custom Cast receiver app, casting downloaded (offline) videos from the phone's storage,
and captions on the TV. Captions on the TV would need the receiver or `:server` to
transcribe, since the phone no longer decodes the audio.
