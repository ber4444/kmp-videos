# Apollo Videos

A Compose Multiplatform (Android + iOS + wasmJs) app for streaming live and
recorded HLS event streams, built on **Media3/ExoPlayer** (Android) and
**AVPlayer** (iOS) with a standalone KMP playback SDK (`:mediakit`).

Live on [Google Play](https://play.google.com/store/apps/details?id=com.livingpresence.inner.circle.squared)
and [Apple TestFlight](https://testflight.apple.com/join/YBHu9W7V)

Read about it: [Live, translated captions on mobile video](https://medium.com/proandroiddev/live-translated-captions-on-mobile-video-73adcc6e0111) (ProAndroidDev)

## Features

- **Public concerts or Discord sign-in.** The photo landing screen offers
  *Concerts* for public videos without an account, or *Connect to Discord* for
  the Apollo feed. Concerts loads the concert list from `:server` and offers a
  *Back* button to return to sign-in. Discord uses OAuth2 authorization-code
  with PKCE; `:server` verifies Apollo membership before issuing the member feed
  addresses. A non-member still sees *"User must be on the Apollo server."*
  The Discord refresh token is stored in `SharedPreferences` on Android, the
  Keychain on iOS, and `localStorage` on web. Membership is re-verified on every
  launch, once the app is on screen: Discord rotates the refresh token on each
  use, so a refresh whose reply is lost to a launch that is already off screen
  signs the member out. *Sign out* clears the saved session, in-memory token and
  issued host. Concerts play without live captions: the
  caption menu is hidden and no Soniox session starts. Captions remain for the
  Discord feed. See
  [Where the feed comes from](#where-the-feed-comes-from).
- **Adaptive streaming.** Genuine client-side ABR synthesized from four
  unadvertised sibling renditions, with viewport-aware track selection so the
  chosen quality matches the surface size.
- **Live & recorded playback.** Live-vs-VOD is inferred from playlist inspection;
  live events expose a LIVE badge and jump-to-live, and the seek bar tracks a
  growing Wowza nDVR window without drift.
- **Live captions, translated in-band.** Real-time captions for live events, in the
  viewer's choice of 22 languages off the same English audio. These are **cloud
  streamed**: while captions are on, the *media's* audio leaves the device for
  Soniox — never the microphone, for which the app holds no permission. On-device
  recognition was tried first and could not do it (see
  [ADR 0001](./docs/adr/0001-cloud-streaming-asr-for-live-captions.md)). The chosen
  language persists across videos and app restarts, and captions auto-start in it;
  off by default on first launch. The app ships no transcription key: `:server`
  mints a single-use one per session.
- **Android playback gestures.** Double-tap the left or right side of the video
  to skip backward or forward. Hold a playing, seekable video to watch at 2×
  until you release.
- **Pinch-to-zoom on Android and iOS.** Zoom the picture up to 4× and pan with
  two fingers; pinch back to 1× to restore the full frame. Captions and controls
  keep their normal size.
- **Thumbnail feed with scrub preview.** Poster tiles and a scrub-preview bubble 
  are powered by an ExoPlayer frame engine on Android, and native `AVAssetImageGenerator` 
  on iOS, avoiding the overhead of N full per-tile players.
- **Flexible presentation.** Light and dark themes that follow the system setting
  (so the status-bar icons stay legible over the edge-to-edge feed), a fit/fill/zoom
  resize matrix for both horizontal and vertical (9:16) video, rotate-to-fullscreen,
  auto-hiding controls, buffering/error UX, and a stats overlay + quality menu.
- **Android XR spatial mode.** On an Android XR headset the player opens in
  Home Space as an ordinary window, and a *Full Space* button in its top bar
  moves it into Full Space. There the video plays in a movable, resizable
  `SpatialPanel`, the player controls sit in an `Orbiter` anchored under it, and
  live captions, while on, scroll in a transcript panel of their own beside the
  video. See [Android XR](#android-xr).
- **Background & Picture-in-Picture.** Playback is owned by a `MediaSession`
  service (surviving config changes), with PiP aspect-clamped for vertical video
  and background audio constrained to the low-bitrate audio-only tier.
- **Remotely-curated extras.** Beyond the numbered events the server exposes, the
  feed appends videos listed in a plain-text manifest fetched from outside the
  repository (a secret gist), whose URL `:server` issues per account. A
  pull-to-refresh re-reads it immediately. See
  [Where the feed comes from](#where-the-feed-comes-from).
- **Offline downloads.** Bounded (VOD) events download via WorkManager (Android) 
  and `AVAssetDownloadURLSession` (iOS) into a cache shared with playback; 
  truly-live events get no download affordance.
- **Cross-platform Parity.** A seamless unified experience across Android, iOS, and Wasm. 
  The app features native in-app Web navigation, unified UI aesthetics across all targets, 
  hardware-accelerated thumbnail extraction on iOS via `AVAssetImageGenerator`, and robust 
  native iOS background HLS downloading using `AVAssetDownloadURLSession`.

## Feature Matrix

| Feature | Android | iOS | Web (Wasm) |
| :--- | :---: | :---: | :---: |
| **Live STT Captions** (Soniox WebSockets, keys minted by [`:server`](./server)) | ✅ | ✅ | ✅ |
| **Translated Captions** (Soniox in-band; device language, or any of 22 picked from a menu) | ✅ | ✅ | ✅ |
| **ABR Ladder Synthesis** (from sibling renditions) | ✅ | ✅ | ✅ |
| **Viewport-Aware ABR** (auto-caps to screen size) | ✅ | ✅ | ✅ |
| **Manual Quality Override** (Auto, 720p, audio, etc) | ✅ | ✅ | ✅ |
| **Scrub Frame Previews** (floating thumbnail) | ✅ | ✅ | ✅ |
| **Live Event DVR** (drifting seekbar & jump-to-live) | ✅ | ✅ | ✅ |
| **Pillarboxing & Orientation Handling** | ✅ | ✅ | ✅ |
| **Background Audio** (auto-shifts to audio-only tier) | ✅ | ✅ | ✅ |
| **Picture-in-Picture (PiP)** | ✅ | ✅ | ✅ |
| **Remote Extras Manifest** (issued per account by `:server`) | ✅ | ✅ | ✅ |
| **Offline HLS Downloads** | ✅ | ✅ | ❌ |
| **Preview Disk Caching** (persisted between sessions) | ✅ | ✅ | ❌ |
| **Memory Governor** (OOM prevention during PiP/bg) | ✅ | ❌ | ❌ |

## Caption provider evaluation

The live-caption provider choice is backed by a reproducible, record/replay eval
harness in [`eval/`](./eval) that scores Deepgram and Soniox against a domain-specific
golden set of event audio — batch WER/CER, domain-term recall (Entity F1),
keyterm-boosting impact, and real-time streaming realism (flicker + finalization
latency). On this material **Soniox clearly outperforms Deepgram** (0.242 vs 0.350
normalized WER; 0.77 vs 0.49 Entity F1), which is why **Deepgram is now switched off**:
Soniox is the only provider the app reaches at runtime. The harness still scores both —
re-running the comparison is the point of keeping it. Run
[`eval/run_eval.sh`](./eval/run_eval.sh) to regenerate the scorecard at
`eval/reports/scorecard.md` (generated output, not checked in); see
[`eval/README.md`](./eval/README.md) for the methodology.

Soniox also decides the caption *language*. The events are spoken in English, but Soniox
translates in-band — translated tokens arrive on the same websocket, chunk by chunk, at no
extra cost — so the captions can be written in whatever language the viewer reads: a
Russian phone reads Russian off the same English audio, with no second service in the path.
The player's caption button is a menu whose first row ("No translation") runs nothing at all,
whose second is the device's own language — resolved per session, and skipped when the device
already speaks English or is set to one of the few languages Soniox does not cover — and
whose remaining rows are plain English captions plus the 22 languages this audience reads, for
anyone whose system language is not the one they read comfortably. Every video starts on the
first row: captions are metered, so a language picked once is not left running on everything
watched after it.
Deepgram's streaming API has no translation, so it could only ever caption in English —
the reason it was switched off rather than kept as a runtime alternative. Its client still
compiles and the provider switcher still exists in the source (`CaptionProviderButton`), but
nothing renders the switcher, so no audio can be routed to it. Restoring the choice means
rendering that button again — and updating the privacy policy, which now names Soniox alone.

## Architecture

```
:androidApp        — Android application module: MainActivity, manifest
                     (services, permissions, Discord redirect filter), signing
:composeApp        — app UI (feed, login, player), navigation, DI wiring, and
                     every platform playback integration
  commonMain       — shared UI, app state, composeResources
  androidMain      — ExoPlayer (in PlaybackService), DownloadsService/DownloadCenter,
                     PreviewFrameEngine, MemoryGovernor, LadderMediaSource
  iosMain          — AVPlayer playback (UIKitView + AVPlayerLayer cinterop),
                     PiP, background audio, native offline downloads
  wasmJsMain       — thin web target (poster tiles + in-app player screen)
:mediakit          — KMP playback SDK: pure-Kotlin core, commonMain only, no
                     platform sources
  commonMain       — PlaylistInspector (pure-Kotlin HLS parser), LadderSynthesizer
                     (multivariant playlist builder), LadderResolver (JIT rendition
                     probing), EventCatalog (parallel event probing), MediaKitConfig,
                     EventInfo/ProbedRendition/RenditionTier models
```

`:mediakit` holds the platform-independent HLS/ABR brain — parsing, ladder
synthesis, rendition probing — and nothing else; it compiles for Android, JVM,
iOS and wasm purely from `commonMain`. The Android playback engine that consumes
it is **owned by a `MediaLibraryService`** in `composeApp/src/androidMain`, not by
a composable, so it survives config changes and enables background audio/PiP. Its
browse tree is also what Android Auto shows: in a car the app is an audio app that
lists the feed and plays the ladder's audio-only tier. A second tab lists the
phone's finished downloads and plays them from disk, so the car has something to
play with no signal. It shows the same downloads the phone's gallery would for
whoever is signed in. Android Auto runs no parked
video apps, so video in the car is not an option there. While the phone is
connected to Android Auto, it plays audio only too, whether a video started before
or after connecting, and it takes the video back once the car is gone.

### Explicit API mode

Both KMP modules compile with `explicitApi()`, so every declaration states its
visibility — but they use it for opposite reasons:

- **`:mediakit`** is an SDK, so `public` is the point: that surface is tracked in
  `mediakit/api/` and checked by `apiCheck`.
- **`:composeApp`** is internal by default. Whatever it makes public is exported
  into the `ComposeApp.framework` Objective-C header that Swift imports, and
  becomes API `:androidApp` can reach into. Only the host entry points are
  public: `HostBridge`, `PipController`, `DiscordConfig`, `DiscordAuthBroker` and
  `TranscriptionSecrets` for `:androidApp`; `mainViewController` and
  `handleDeepLink` for Swift; `main` for wasm.

A new declaration in `:composeApp` should be `internal` unless one of those hosts
calls it. Keep an `expect` and its `actual`s at the same visibility, and make test
fakes `internal` too — a public fake that implements an internal interface fails
to compile (`EXPOSED_PARAMETER_TYPE`).

## Android XR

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

## Possible future work

- Rename `:composeApp` to `:shared` and extract a separate `:webApp` — the full
  platform restructure JetBrains recommends. The current split keeps iOS and
  wasm in `:composeApp`.
- Extract repeated build configuration into convention plugins.

## Building

### Android

Runs on **Android 7.0+** (`minSdk = 24`, kept in step across `:androidApp`,
`:composeApp` and `:mediakit` — current androidx no longer supports API 23).
Compiles against API 37.2 and targets API 37.

```bash
./gradlew assembleDebug            # debug APK → androidApp/build/outputs/apk/debug/
./gradlew installDebug             # install on a connected device
```

#### Release signing

Release builds are signed with the Play upload key, which lives outside the repo.
Create `~/key.properties` pointing at your keystore:

```properties
storeFile=/absolute/path/to/upload-keystore.jks
storePassword=...
keyAlias=upload
keyPassword=...
```

`androidApp/build.gradle.kts` reads that file and wires it into the `release`
build type. When it is absent — a fresh clone, or CI — release falls back to the
debug key, which installs locally but is rejected by Play on upload.

```bash
./gradlew :androidApp:bundleRelease   # AAB → androidApp/build/outputs/bundle/release/
```

Release builds run R8 with resource shrinking on (`isShrinkResources`).
`androidApp/proguard-rules.pro` deliberately keeps no package wholesale: the
libraries ship their own consumer rules, and AGP derives keeps for every
component in the manifest. Restating those as blanket `-keep` rules only hides
classes from R8 — dropping them took the release AAB from 10.29 MB to 7.98 MB.

#### Foreground services and runtime permissions

The Android app runs two foreground services, both declared in
`androidApp/src/main/AndroidManifest.xml` and both declared to Google Play:

| Service | Type | Purpose |
| --- | --- | --- |
| `PlaybackService` | `mediaPlayback` | Keeps ExoPlayer and the `MediaSession` alive for background audio, lock-screen controls, and PiP; exported so Android Auto can browse and control it |
| `DownloadsService` | `dataSync` | Runs user-initiated offline downloads to completion with a progress notification |

`POST_NOTIFICATIONS` is a runtime permission from API 33 and is requested on
launch by `MainActivity`. Denying it does not break playback or downloads, but
the system silently drops both services' notifications — no lock-screen transport
controls and no download progress.

> **Note.** On Android 15+ a `dataSync` foreground service is capped at 6 hours
> per 24, and Google steers user-initiated downloads toward user-initiated data
> transfer jobs (`JobInfo.Builder.setUserInitiated(true)`). media3's
> `DownloadService` is still on the older path.

> **Compose resources note.** The `com.android.kotlin.multiplatform.library`
> plugin assembles `composeResources/` for iOS and wasm but produces nothing for
> Android, so any `Res.drawable.*` lookup compiles and then throws
> `MissingResourceException` at runtime. The landing background works around this
> by reading the host module's `res/drawable` copy through
> `HostBridge.backgroundDrawableResId`. Any future shared resource needs the same
> treatment until the plugin gap is closed.

### iOS

Runs on **iOS 16.0+** (`deploymentTarget` in `iosApp/project.yml`).

```bash
./gradlew :composeApp:linkDebugFrameworkIosSimulatorArm64   # Compose framework incl. the AVPlayer cinterop
```
A runnable SwiftUI host app lives in `iosApp/` (generated from
`project.yml` via `xcodegen`):
```bash
cd iosApp && xcodegen generate
xcodebuild -project ICSApp.xcodeproj -scheme ICSApp \
    -sdk iphonesimulator -destination 'platform=iOS Simulator,name=iPhone 17' build
```

#### Device / Release build

For a physical arm64 device or an App Store archive, build the **release**
framework and target `iphoneos`:

```bash
./gradlew :composeApp:linkReleaseFrameworkIosArm64
cd iosApp && xcodegen generate
xcodebuild archive -project ICSApp.xcodeproj -scheme ICSApp \
    -configuration Release -sdk iphoneos \
    -archivePath ../build/ios/ICSApp.xcarchive
xcodebuild -exportArchive \
    -archivePath ../build/ios/ICSApp.xcarchive \
    -exportPath ../build/ios/ipa \
    -exportOptionsPlist ExportOptions.plist
```

The Xcode project dynamically selects the right framework via build settings in
`project.yml`: `KOTLIN_TARGET[sdk=iphoneos*] = iosArm64` and
`KOTLIN_FRAMEWORK_BUILD_TYPE[config=Release] = release`, so no manual path
switching is needed.

#### Codemagic CI/CD

Store builds run on [Codemagic](https://codemagic.io/). `codemagic.yaml` in the
project root defines two workflows, meant to run **weekly** from the
dashboard's *Scheduled builds* tab (Codemagic has no schedule syntax in the
YAML): one schedule per workflow, branch `main`, a weekday and a UTC time.

| Workflow | Builds | Ships to |
| --- | --- | --- |
| `android-release` | `:androidApp:bundleRelease`, signed with the Play upload key | Google Play, `internal` track (`GOOGLE_PLAY_TRACK` to change) |
| `ios-release` | release framework → `xcodegen` → archive → IPA | TestFlight, *Internal Testing* group (also on every push to `main`) |

Neither workflow needs a version bump between runs. Each asks its store for the
highest build number it already holds and ships that + 1: Android through
`-PversionCode=` (the value in `androidApp/build.gradle.kts` is only the floor
for local builds), iOS through `CURRENT_PROJECT_VERSION`, which `project.yml`
wires into `CFBundleVersion`. The user-visible version strings (`versionName`,
`MARKETING_VERSION`) are still bumped by hand when a release deserves one.

Dashboard-side configuration the workflows depend on:

- **App Store Connect API key** — linked as an integration named "Apollo Videos".
  Also used to look up the next build number; the app's numeric Apple ID is
  resolved from the bundle id, or set `APP_APPLE_ID` in `app_secrets` to skip that.
- **Environment group `app_secrets`** — `SONIOX_TOKEN_URL`, `DISCORD_CLIENT_ID`.
  Both workflows refuse to build without `DISCORD_CLIENT_ID`, because an empty
  value ships with the Apollo gate disabled. Not `SONIOX_API_KEY`, and no
  longer `STREAM_HOST`, `EXTRA_VIDEOS_URL` or `APOLLO_GUILD_ID`: these values
  reach `Info.plist` and `BuildConfig`, which ship in cleartext. The addresses
  and the guild id are `fly secrets` on `:server` now.
- **Environment group `google_play`** — `GOOGLE_PLAY_SERVICE_ACCOUNT_CREDENTIALS`
  (marked *Secret*): the JSON key of a Play Console service account with release
  permission on the app. Play requires the very first bundle of an app to be
  uploaded by hand; after that the workflow publishes on its own.
- **Android keystore** — the Play upload keystore, uploaded under *Team
  settings → Code signing identities → Android* with the reference name
  `apollo_videos_upload_key`. The workflow writes it into `~/key.properties`,
  the same file a developer machine uses (see *Release signing* above).

iOS code signing is automatic: the workflow calls `app-store-connect
fetch-signing-files` to provision the certificate and profile on every build.

> **Compose resources note (iOS).** Because the Xcode target links a *prebuilt*
> framework instead of letting Xcode drive Gradle, CMP's own
> `syncComposeResourcesForIos` never runs and nothing would copy
> `composeResources/` into the app bundle — every `Res.drawable.*` lookup would
> throw `MissingResourceException` and kill the app on the landing screen. Two
> pieces close that gap, and neither adds a step to the commands above: the
> framework link task depends on `assemble<Target>MainResources`
> (`composeApp/build.gradle.kts`), and a `Copy Compose resources` build phase
> (`iosApp/project.yml`) copies the result to `<bundle>/compose-resources`.

> **cinterop note.** Kotlin/Native's cinterop (seen from 2.3.x through at least
> 2.4.20) parses the def's `sources = AVPlayerBridge.m` but does not compile the
> Obj-C implementation into the framework, so `_OBJC_CLASS_$_AVPlayerBridge`
> stays undefined at link time. The Gradle build works around this by compiling `AVPlayerBridge.m` to LLVM
> bitcode (`.bc`) and injecting it into the cinterop klib's `natives/`
> directory, where the Kotlin/Native linker picks it up. No manual steps
> needed — `linkDebugFrameworkIosSimulatorArm64` handles it end-to-end.

### Web (Wasm)
```bash
./gradlew wasmJsBrowserDevelopmentRun
```

To serve the production build from a static server:
```bash
./gradlew wasmJsBrowserDistribution
# serve composeApp/build/dist/wasmJs/productionExecutable/
```

## Tests & SDK discipline
```bash
./gradlew :mediakit:jvmTest              # the pure-Kotlin SDK core (JVM)
./gradlew :mediakit:allTests             # the same core on every target
./gradlew :composeApp:testAndroidHostTest # Robolectric unit tests (resize matrix,
                                         # MemoryGovernor tiers, MainViewModel,
                                         # download-state mapping, ASR reconnect)
./gradlew :composeApp:allTests           # adds the commonTest suites
./gradlew :mediakit:apiCheck             # binary-compatibility validation
./gradlew :mediakit:dokkaGenerateHtml    # API docs → mediakit/build/dokka/html
./gradlew koverXmlReport                 # coverage report
```

The `:mediakit` public API surface is tracked under `mediakit/api/` — accidental
binary-breaking changes fail CI. Dokka API docs are published to GitHub Pages on
`main`.

## Privacy

[Privacy policy](https://ber4444.github.io/kmp-videos/privacy/) — the page Google Play links to,
published from [`docs/privacy/`](./docs/privacy) by the `Dokka API docs` workflow job.

The app collects nothing: no analytics, no crash reporting, and no advertising. The one
server the developer operates is [`:server`](./server), which mints a short-lived Soniox
key when captions are switched on. It receives no audio and stores nothing; it does check
the Discord token you already signed in with, to confirm you are on the Apollo server
before spending the transcription account. The Discord refresh token and display name are stored on-device only; the guild list
is checked in memory and discarded. Live captions send the *media's* audio — never the microphone,
for which the app holds no permission — to Soniox, and only while captions are on.

## Configuration

Build configuration is read from `secrets.properties` in the project root. See
`secrets.properties.example` for details.

> **No provider API key goes in that file.** Everything in it is compiled into the
> shipped app — dex constants on Android, `Info.plist` on iOS, the JS bundle on web —
> and all three are readable from a published binary. The Soniox key used to live
> there and therefore shipped to every user; it now lives only in the
> [`:server`](./server) deployment's environment, and the app carries just
> `SONIOX_TOKEN_URL`, the address of the service that mints per-session keys. See
> [server/README.md](./server/README.md). Deepgram is unreachable in the app and its
> key is no longer shipped either; the [`eval/`](./eval) harness takes its keys from
> its own gitignored `.env`.

`SONIOX_TOKEN_URL` is the one value that may be left empty and still work: it falls
back to `TranscriptionSecrets.DEFAULT_SONIOX_TOKEN_URL`, this project's own
deployment, so a fresh clone gets captions with nothing configured. Hardcoding it
is safe because it hands out nothing on its own — every route re-verifies the
caller's Discord token against the Apollo guild and is rate limited per caller, so
knowing the hostname only tells you where to be refused. A fork sets the key to
point at its own service.

Gradle is the single reader of that file on every platform: Android gets `BuildConfig`
fields, wasm a generated constants object, and iOS the gitignored
`iosApp/Secrets.xcconfig` (written by `:composeApp:generateIosSecretsXcconfig`, which the
framework link depends on) whose values `iosApp/project.yml` substitutes into
`Info.plist`. Add an iOS key in *both* those places — `Info.plist` itself is generated by
`xcodegen`, so hand-edits to it are discarded on the next `xcodegen generate`.

### Stream host

Not in this repository, and not in the apps. Every playlist URL is built from one
value — scheme and authority, no trailing slash — and it is a `fly secret` on
`:server`, handed to a member's client at sign-in and to nobody else:

```bash
fly secrets set STREAM_HOST=https://your-host.example:443 --app apollo-videos-tokens
```

It used to live in `secrets.properties`, which kept it out of the repository but
never out of the binary: a `BuildConfig` constant in the dex, an `Info.plist`
entry in the IPA, a string in the web bundle. A host a client streams from is
still on the wire once that client is playing — this is not a secret in the
cryptographic sense, but it is disclosed only to an account that has been
admitted. Concerts are served through `:server`, so viewers who choose Concerts
are not given it either.

`FeedConfig.streamHost` (→ `MediaKitConfig.defaultHost`) tracks whatever the
current account was issued, and is set back to empty for an account issued none,
so probes resolve nowhere rather than reaching a server that account was never
given. `eval/scripts/fetch_clips.py` reads its own host from `WOWZA_HOST`.

### Where the feed comes from

The Discord feed has two sources — the numbered events (`event1`…`event20`)
probed on the Wowza server and a plain-text manifest of extra recordings. The
app holds neither member address. Both are issued per account by `:server` over an
authenticated route, `GET /v1/feed/policy`:

| Account | Stream host | Manifest |
|---|---|---|
| Apollo member | the real host | the members' extras list |
| Review account | *(none)* | its demo list |
| Anyone else | *(none)* | *(none)* — refused at the gate |

The separate **Concerts** option needs no account. The app reads
`GET /v1/concerts/manifest.txt` from `:server`, and every URL on that list points
back at `:server`, which serves the listed streams itself. The list's own address
is a `fly secrets` value (`CONCERTS_MANIFEST_URL`), so editing or replacing it
needs no release. The app does not set the SDK's numbered-event host for
concerts. Pull-to-refresh reloads the list. Concerts have separate
download/thumbnail IDs, and their offline fallback excludes member downloads.
The choice survives activity recreation along with navigation. See
[server/README.md](server/README.md#concerts).

**Apollo membership still gates the Discord feed.** A failed login stays on the
landing page with the membership error; it does not silently open concerts.

A review account gets a manifest and no numbered-event host, so the app loads
only its listed videos. Adding or removing one is a `fly secrets`
change, not a release. See [server/README.md](server/README.md#feed-policy).

The manifest format is unchanged — one video per line, URL first with an optional
title after it, `#` comments and blank lines ignored;
`docs/extra-videos.example.txt` is a copyable starting point:

```
https://your-stream-host.example/vod/a-recording-8-20-26/playlist.m3u8?DVR   A Recording, Aug 20
https://your-stream-host.example/vod/another-recording/playlist.m3u8?DVR
```

Each URL is probed exactly like an event, so extras get the same LIVE badge,
duration label and download affordance; a 4xx drops the entry, anything else
keeps it. Editing the manifest is enough to change the feed — no release needed.
Use a gist raw URL *without* the revision hash, or the manifest is frozen at the
revision you pinned.

A **secret gist** is the intended host for these lists, and is *unlisted, not
access-controlled*: anyone with the raw URL can read it. Member and demo lists
reach only admitted accounts, and the concert list stays on the server.
Recordings that need real privacy still want signed URLs or a backend that
authorizes each viewer.

**The service is a dependency of playback, not just of captions**, for the
Discord feed and for Concerts alike. The apps
distinguish the failure modes so an outage is not an eviction: a `403` is
terminal and clears the stored session, while an unreachable service, or a `503`
from one that could not get an answer out of Discord, leaves the session intact
and offers a retry. At the landing page that retry resumes the stored session
(a token refresh and the policy request again) rather than opening Discord's
consent screen. A `403` that reaches the gallery, after the gate admitted the
account, is shown as such, with a button back to the landing page, whose gate
re-checks the stored session. The gate and the gallery share one policy client, so a
launch asks once: the gallery opens on the policy the gate was just issued.

### Discord / Apollo gate

The landing screen's gate reads one more value from the same `secrets.properties`.
It is not a secret — the client id is public by design — but it lives there so a
fork configures its own Discord application:

| Key | Where to get it |
| --- | --- |
| `DISCORD_CLIENT_ID` | Discord Developer Portal → your application → OAuth2 → Client ID |

`APOLLO_GUILD_ID` is **not** an app value. The membership check runs in `:server`,
which requires the snowflake in its own environment and refuses to boot without
it — `fly secrets set APOLLO_GUILD_ID=…`. Copy it by enabling Developer Mode in
Discord, then right-clicking the Apollo server icon → *Copy Server ID*.

Register these redirect URIs on the application (OAuth2 → Redirects) — they must
match byte-for-byte or Discord rejects the request:

- Android & iOS: `discord-<DISCORD_CLIENT_ID>:/authorize/callback`
  — Discord mandates this exact shape for mobile deep links (note the **single**
  slash, and the `discord-` prefix). Arbitrary schemes are rejected by the portal.
- Web: the URL the wasm bundle is served from (origin + path, no query/fragment)

Also enable **Public Client** on the OAuth2 page. PKCE is mandatory for mobile
deep links, and the public-client flag is what lets the token exchange omit the
client secret — without it the exchange fails with `401 invalid_client`.

The Android manifest's redirect scheme is generated from `DISCORD_CLIENT_ID` (see
`androidApp/build.gradle.kts`), so the intent filter and the redirect URI cannot
drift apart. iOS gets the same guarantee: `:composeApp:generateIosSecretsXcconfig`
derives `DISCORD_REDIRECT_SCHEME` from the same value, and `iosApp/project.yml`
registers it under `CFBundleURLTypes`. Nothing to set by hand.

Leaving `DISCORD_CLIENT_ID` empty disables the gate — the button then reports that
sign-in is not configured rather than opening a broken authorization URL.

The `guilds` scope is still requested even though the app never reads the guild
list: the token this flow returns is what `:server` presents to Discord when it
makes the membership call. Dropping the scope would break the gate from the far
end.
