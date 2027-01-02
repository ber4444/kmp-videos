# CLAUDE.md

Apollo Videos: a Compose Multiplatform app (Android, iOS, wasmJs) that plays
live/recorded HLS from a Wowza nDVR server, synthesizes a client-side ABR ladder
from unadvertised sibling renditions, and captions it live through Soniox. The
README and `docs/` explain *why* things are the way they are; this file is the
working summary. When the two disagree, the code wins — fix whichever doc is stale.

## Modules

| Module | What it is |
| --- | --- |
| `:androidApp` | Android application shell: `MainActivity`, manifest (two foreground services, Discord redirect filter), signing, R8 config |
| `:composeApp` | All app UI and every platform integration. Source sets: `commonMain`, `androidMain`, `iosMain`, `wasmJsMain`, plus `nonAndroidMain` (shared parent of iOS + wasm, added by extending the default hierarchy template — not with manual `dependsOn`) |
| `:mediakit` | Pure-Kotlin playback SDK (HLS parsing, ladder synthesis, rendition probing). `commonMain` only; `androidMain` holds just a manifest. Has a public, ABI-checked API |
| `build-logic/` | Included build with the convention plugins every module applies: `apollo.kmp.library` (`:composeApp`, `:mediakit`), `apollo.android.application` (`:androidApp`), `apollo.explicit.api`, `apollo.kotlin.jvm` (`:server`). `ApolloBuild.kt` holds the shared JDK, minSdk and compileSdk |
| `:server` | Ktor token and feed-policy service on Fly.io (`apollo-videos-tokens`). Holds the Soniox key, `STREAM_HOST`, manifest URLs, and the Apollo guild check |
| `iosApp/` | SwiftUI host, generated from `iosApp/project.yml` by `xcodegen`; it links a *prebuilt* `ComposeApp.framework` |
| `eval/` | Python caption-provider eval harness (own venv, own gitignored `.env`) |
| `e2e/` | Playwright smoke test that the wasm production build renders something |
| `web/`, `tools/deploy_web.sh` | Static Caddy host for the wasm build on Fly.io (`apollo-videos-web`); the script builds `wasmJsBrowserDistribution` and runs `flyctl deploy`. `fly-deploy.yml` runs it weekly, and deploys `:server` too |

Package root: `com.livingpresence.inner.circle.squared`. There's no DI framework:
wiring is by constructor (`rememberMainViewModel()` in `App.kt`).

## Commands

```bash
# Android
./gradlew assembleDebug
./gradlew :androidApp:bundleRelease          # R8 + resource shrinking; debug-signed without ~/key.properties

# Tests (what CI runs)
./gradlew :mediakit:testAndroidHostTest :composeApp:testAndroidHostTest
./gradlew :mediakit:apiCheck
./gradlew -PserverOnly=true :server:test     # no Android SDK needed
(cd eval && python -m pytest tests -q)       # needs eval/requirements.txt; offline, no keys

# More tests
./gradlew :mediakit:jvmTest                  # fastest loop for SDK logic
./gradlew :mediakit:allTests                 # SDK on every target
./gradlew :composeApp:allTests               # adds the commonTest suites
./gradlew koverXmlReport                    # off in CI: Kover doesn't work with KMP on AGP 9 yet

# iOS (macOS only)
./gradlew :composeApp:linkDebugFrameworkIosSimulatorArm64
cd iosApp && xcodegen generate && xcodebuild -project ICSApp.xcodeproj -scheme ICSApp \
    -sdk iphonesimulator -destination 'platform=iOS Simulator,name=iPhone 17' build

# Web
./gradlew wasmJsBrowserDevelopmentRun
./gradlew wasmJsBrowserDistribution && python3 e2e/test_wasm_not_empty.py   # needs playwright

# SDK docs (Dokka 2: the old `dokkaHtml` task is a disabled V1 stub)
./gradlew :mediakit:dokkaGenerateHtml
```

Store builds run on GitHub Actions: `app-release.yml` runs Mondays 06:23 UTC
(or by hand), picks one version name and calls `android-play-internal.yml` (Play
internal track) and `ios-testflight.yml` (TestFlight); merging to `main` ships nothing.
Both look up the next build number from the store at build time, so don't bump
`versionCode` or `CURRENT_PROJECT_VERSION` for them. Don't bump the version name
either: `app-release.yml` takes it from the newest `vMAJOR.MINOR.PATCH` tag, bumps its
minor part (`tools/release/app_version.py`), passes it as `-PappVersionName` /
`MARKETING_VERSION`, and tags the commit with a GitHub release once a store accepts
the upload. The "Store releases on GitHub Actions" section of `docs/building.md`
explains the tags and lists the secrets and variables the workflows need.

The Robolectric suites live in `composeApp/src/androidHostTest`. Most CI jobs run
on Linux, where the iOS targets are disabled. The `ios` job runs on macOS: it links
the simulator framework, AVPlayerBridge included, and runs
`:composeApp:iosSimulatorArm64Test`. It doesn't touch Swift or `iosApp/`, so if you
change those, build the app locally. Only `ios-testflight.yml` builds the app itself,
on release runs and on pull requests that change that workflow.

Toolchain: **JDK 21 everywhere, one version.** The Gradle daemon
(`gradle/gradle-daemon-jvm.properties`), compilation (`jvmToolchain`, `jvmTarget` and
`:androidApp`'s `compileOptions`, all set once in `build-logic`'s `ApolloBuild`),
`build-logic`'s own `jvmToolchain(21)`, every `setup-java` step in the GitHub
Actions workflows, the `JAVA_HOME_21_arm64` (the Mac runner's own JDK) taken by
`build.yml`'s `ios` job and `ios-testflight.yml`, and the `server/Dockerfile` base
images. Raise it in all of these together, never in one. Regenerate the daemon file with
`./gradlew updateDaemonJvm --jvm-version=21` rather than hand-editing it — the
`toolchainUrl` entries are per-platform foojay package downloads that have to match
`toolchainVersion`. Versions live in `gradle/libs.versions.toml`, but the Kotlin, AGP and
Compose plugin versions are *also* pinned in `settings.gradle.kts`
`pluginManagement`, which is evaluated before the catalog exists. Bump both together.

## Explicit API mode

`:composeApp` and `:mediakit` both apply `apollo.explicit.api`, which turns on
`explicitApi()`. Every declaration needs a visibility modifier, or the build fails.

- **`:composeApp`: default to `internal`.** Anything public is exported into the
  `ComposeApp.framework` Objective-C header and becomes API `:androidApp` can
  reach. The only public declarations are host entry points:
  - for `:androidApp`: `HostBridge` (including `enablePlaybackMeter`), `PipController`,
    `DiscordConfig.clientId`, `DiscordAuthBroker.deliver`/`isAuthRedirect`,
    `TranscriptionSecrets.sonioxTokenEndpoint`
  - for Swift: `mainViewController()`, `handleDeepLink()`, and `CarPlayBridge` with the
    classes it hands out (`CarFeedRow`, `CarNowPlaying`, `CarObservation`). Nothing calls
    the bridge yet: the CarPlay scene is a later phase of `docs/carplay-plan.md`
  - for wasm: `main()`

  Make something public only when one of those hosts calls it, and give the
  public declaration an explicit return type.
- Keep an `expect` and all its `actual`s at the same visibility.
- Test doubles that implement internal types must be `internal` too, or the
  compile fails with `EXPOSED_PARAMETER_TYPE`.
- Compose resources are internal (`publicResClass = false`).
- **`:mediakit`: public is the SDK surface.** Any public API change shows up in
  `mediakit/api/jvm/mediakit.api` and `mediakit/api/android/mediakit.api`. Run `./gradlew :mediakit:apiDump` and commit the
  dump as part of the change. An unintended diff there means a binary break.

## Secrets and configuration

- Concerts (the no-account alternative to Discord login) come from `:server`:
  `FeedConfig.concertsManifestUrl` is the token service base plus
  `/v1/concerts/manifest.txt`, and the list's URLs point back at the server,
  which serves only the listed streams. Never put a stream host or a manifest
  URL in the app, the docs or the repo; they belong in `fly secrets`
  (`CONCERTS_MANIFEST_URL` for this list).
- The Concerts page's note on the next videos comes from `:server` too
  (`/v1/concerts/upcoming`), which reads the dates off the web pages in
  `CONCERT_CALENDAR_URLS`. Neither the app nor the repo may name that website: the note
  gives times only, in the viewer's time zone. Around a start time the page looks for the
  concert by itself, once a minute until one is live (`LookForDueConcert`), and the note
  says it is starting instead of skipping to the next date.
- Concerts are always published at the same few addresses, all of which stay on the list,
  so nobody adds a concert to it, and an address doesn't tell one concert from another.
- `secrets.properties` (gitignored; copy `secrets.properties.example`) holds only
  `SONIOX_TOKEN_URL` and `DISCORD_CLIENT_ID`. Both are optional: an empty token
  URL falls back to `TranscriptionSecrets.DEFAULT_SONIOX_TOKEN_URL`, and an empty
  client id disables the Discord gate.
- **Never put a credential in `secrets.properties`.** Every value in it ships in
  the binary: a `BuildConfig` constant in the dex, an `Info.plist` entry in the
  IPA, a string in the JS bundle. Provider keys and stream addresses belong in
  `:server`'s environment (`fly secrets set …`): `SONIOX_API_KEY`, `STREAM_HOST`,
  `EXTRA_VIDEOS_URL`, `APOLLO_GUILD_ID`, `TEST_USER_IDS`, `DEMO_VIDEOS_URL`,
  `CONCERTS_MANIFEST_URL`, `CONCERT_CALENDAR_URLS`.
- Gradle is the only reader of the file. Android gets `BuildConfig` fields
  (`androidApp/build.gradle.kts`), wasm gets a generated `TranscriptionKeys` object,
  and iOS gets the gitignored `iosApp/Secrets.xcconfig` from
  `:composeApp:generateIosSecretsXcconfig`. To add an iOS key, add it to
  `iosSecretKeys` in `composeApp/build.gradle.kts` **and** to `iosApp/project.yml`.
  Never hand-edit `Info.plist`: `xcodegen` regenerates it.
- Release signing reads `~/key.properties`, outside the repo. Without it, release
  falls back to the debug key.
- `eval/` keeps its own keys in `eval/.env`, separate from the app's.

## Conventions and traps

- **minSdk (24) and compileSdk (37.2) are set once**, in `build-logic`'s
  `ApolloBuild`, for `:androidApp`, `:composeApp` and `:mediakit` alike. A module
  that needs an Android setting the others share should get it from a convention
  plugin, not a hand copy. CI's `sdkmanager` step installs the compileSdk platform,
  so move it with a compileSdk bump. iOS deploys to 16.0 (`iosApp/project.yml`).
- **`Res.drawable.*` throws `MissingResourceException` on Android.** The KMP
  Android library plugin packages no `composeResources/` for Android. Shared
  images go through the host's `res/drawable` via `HostBridge`; see
  `backgroundDrawableResId`. On iOS, resource assembly is tied to the framework
  link, and an Xcode build phase copies the result. Don't unwire either.
- **The AVPlayer cinterop needs a workaround.** `AVPlayerBridge.m` is compiled to
  bitcode and injected into the cinterop klib's `natives/`, because cinterop
  ignores the def's `sources =`. If you call a new AVPlayer method from Kotlin,
  route it through `composeApp/native/avplayer/cinterop/AVPlayerBridge.{h,m}`:
  cinterop doesn't merge AVPlayer's category methods.
- **AVPlayer doesn't survive a dropout of some 20 seconds or more.** Usually it gives
  up: it posts `AVPlayerItemFailedToPlayToEndTime`, pauses itself and never asks for
  data again, even with the connection back. Now and then it stays waiting instead, and
  reports nothing. Neither play nor a seek revives the item. Only a new one does, which
  `GiveUpRecovery` loads once the stream answers again, as does `AVPlayerBridge.play`
  after a give-up. Both go to where the viewer moved during the outage, if they did:
  `AVPlayerBridge` keeps the target of an unfinished seek, because AVPlayer's current time
  falls back to the old spot as it gives up. Seek through the bridge, not the player. Code
  that reads the rate or `timeControlStatus` sees a plain pause
  after a give-up, so check `hasGivenUp` too. Test player changes with the link cut for
  40 s, not only slowed, and with connections *refused*: on a link that merely goes
  quiet AVPlayer often recovers by itself.
- **On iOS, don't judge the link by the player's downloads on the audio-only tier.** They are
  12 KB each and mostly wait for the answer, so 8 Mbps reads as 0.65. `DropoutQualityRestorer`
  has a video segment timed instead (`measureLink`) before it reloads to get the picture
  back. On the video tiers it takes the rate while something was downloading
  (`transferSeconds`), not bytes over the clock: at the live edge the buffer is full, so those
  never exceed what the tier takes, and an iPad stayed on 360p on a 300 Mbps link. It also
  waits until the live edge has moved, as a reload into an event that stands still is wasted.
  A reload throws away all that is loaded, so it is made only with a whole ladder just served:
  one that began as the server went down cost an iPad the 27 s it had, and a minute of nothing.
  And nothing else may download next to the player on a slow link: at 500 kbps two scrub
  previews cost the concert its picture, hence `ScrubPreviewGate`.
- **On iOS a reload of a live event goes back to the live edge, unless the viewer had gone
  back or paused.** `LiveEdgeKeeper` decides, for every reload `AVPlayerBridge` makes.
  AVPlayer gives a live stream no duration, so the player shows no slider, and Jump to live
  only once the viewer is behind (below). Don't judge by the position at the reload:
  in an outage the seekable end stands still while the buffer plays out, so every viewer
  ends up past it. A live stream normally plays 1 to 7 s *past* the seekable end.
- **On Android the service player waits out a lost connection instead of failing.**
  With Media3's defaults it fails once its buffer runs out, and stays failed when the
  connection returns. `LostLinkPolicy` retries such loads for as long as it takes, so the
  player stays in `STATE_BUFFERING` and the service in the foreground: Android 17 won't let
  a failed player start its sound again from the background. The screen says so meanwhile
  (`LostLink`), and Pause works. Media3 still fails it after 10 minutes of buffering. An event
  opened offline fails after the usual few tries, because it has no ladder until Retry resolves one,
  and so does a refusal by the server. An overloaded server's 408, 429 and 5xx are no refusal: they
  are waited out the same way, and the screen says that the server is overloaded. Test with Wi-Fi and mobile data *off* as well as
  with a link that goes quiet: only the first made Media3 fail within 20 s.
- **On Android a lost decoder doesn't end playback either.** Android takes video decoders away
  when it runs short, and one can fail by itself; Media3 fails the player for both. Entering
  Android XR's Full Space did it (#199). `recoverLostDecoder` prepares the service's player
  again at once, at the same position, up to 3 times a minute. After that the error overlay
  shows, as the stream may be what can't be decoded. Retry keeps the viewer's place after a
  decoder that was taken away, but starts over after one that failed (`screenStart`).
- **A live event comes back by itself on all three platforms, from an overloaded server too.**
  `GiveUpRecovery` (`commonMain`) decides for iOS, the web (`WasmPlayback`) and Android's live
  events (`LiveRecovery`): it asks the server for the playlist, further and further apart and never
  all viewers at once (`spreadOut`), and loads the stream again once it is served, always with a
  freshly resolved ladder, because an overloaded Wowza forgets its sessions and every address in the
  old one is a 404 then. `LivePulse` tells a busy server from an event that stands still, which
  would otherwise be reloaded for nothing. Count a reload before it starts: Android's player plays
  the new item before `reloadAndPlay` returns, `check()` then cancels it, and the tries never got
  further apart. A ladder that came without a low tier is replaced only while playback is frozen
  anyway (`LadderUpgrade`). Leave a tier that failed alone for a few seconds only, and not at all if
  the others failed too: all there is to load comes in at once when the server is back, and 25 s of it
  played at 360p. hls.js stops loading for good at a fatal error, so it is told to go on
  while the buffer lasts. Test it against a server that
  can answer 503, hang, expire the links, stop the event and slow down while the players run.
- **The Android player keeps the screen on itself** (`KeepScreenOn`). Media3's Compose surface
  doesn't, unlike `PlayerView`, so the screen went off in the middle of a video, and that swaps
  the video for its sound.
- **A link that is only slow says "Slow connection" on both platforms, after a 2 s stall.**
  `SlowLinkMonitor` decides when. iOS feeds it from `IosPlayback`'s 250 ms look, Android
  from `PlayerState`'s 500 ms poll, and `PlayerState.linkNotice` picks what Android shows: a
  lost connection outranks a slow one, and nothing shows before the first frame but "sound
  only".
- **On Android and the web, a link that can't carry 160p gets the sound without a picture**
  (`SoundOnlyFallback`). AVPlayer drops to the ladder's audio-only tier by itself; ExoPlayer
  and hls.js can't (below), and at 250 kbps ExoPlayer froze for 2.5 s about every 9 s. So with the
  buffer nearly empty and the link below what 160p takes, `BackgroundAudioSwapper` makes the
  swap it makes for a hidden screen, without the grace period, and `WasmPlayback` loads the
  `_aac` chunklist in place of the ladder. The players' estimates leave out the wait for the
  server's answer, and an overloaded one may take a second to begin, so the last segment's own rate
  counts too (`segmentRate`), and `measureLink` times the wait as well. The picture comes back once a
  160p segment, timed with `measureLink`, arrives with room to spare; the estimate alone can't
  tell, as audio segments are too small. The server declares 160p at 262 kbps and it takes
  about 356, hence the margins. Test it with `drop` *and* recovery, and near 300 kbps, where a
  careless threshold would flip back and forth.
- **R8**: `androidApp/proguard-rules.pro` deliberately has no blanket
  `-keep class pkg.** { *; }` rules. Libraries ship their consumer rules, and AGP
  keeps manifest components. Add a targeted rule only for a demonstrated
  reflective need, and smoke-test the minified release build.
- **The media notification's small icon has a pinned resource ID.** Android Auto
  remembers that icon (Media3's `media3_notification_small_icon`) by its ID
  across app updates. `androidApp/stable-resource-ids.txt` holds it at
  0x7f050058 through aapt2's `--stable-ids`. Without the pin, adding or removing
  any resource can move the ID, and the dashboard's media card then shows a blank
  or wrong badge. The resource link fails if a pinned resource comes out at any
  other ID, for example after Media3 renames the icon. Pin a resource there too if
  something outside the app keeps its ID. The file takes no comments.
- **Neither an address nor an event number identifies a concert.** Every public concert is
  published at one of the same two addresses, and its number is its place in the list, which
  moves. Matched by those, an old download played in place of the next concert and lent it its
  tick and poster. `RecordingIdentity.kt` (`commonMain`) has the rule both platforms use: a
  recording is its address plus its length, a live stream is never what was downloaded, and a
  stream whose length isn't known matches nothing. Look a download up with `downloadOf` or
  `downloadToPlay`, and cache pictures under `pictureKey`. Titles don't count: they are typed
  by hand, often late. A download's URL carries the length as a fragment (`#recording=…`,
  `RecordingTag`), which is never sent to a server. On Android it is part of the cache key, so
  don't strip it there: without it, downloading the new concert read the old one's playlist
  from the cache and saved the old recording again. A download from before the tag is measured
  from its own media.
  Once a newer video is at the address, the older download is removed (`replacedBy`,
  `removeReplaced`), in every feed alike, and the new one is left for the viewer to download.
  Removing needs proof: a *finished* recording more than a minute longer or shorter. A failed
  or offline check is none, nor is a live stream, as a cut-off playlist looks live too. A
  download that is playing is removed only after it stops. Every feed load has to reach
  `PublishedFeed`, or nothing is removed.
- **Security dependency floors are listed three times**: the `buildscript` block in
  `settings.gradle.kts`, the `buildscript` block in `build.gradle.kts`, and
  `forceSecurityPatchedVersions()` in `build.gradle.kts`. To raise a floor, change
  every copy that lists it. They are exact versions, not minimums: an entry older
  than what a library requests downgrades it, so check that when raising versions.
  HttpClient 5 has no entry because its pin did exactly that (CVE-2026-71290).
  `io.netty` is forced only on the 4.1 line, because forcing 4.2 requests down
  breaks resolution.
- Android playback is owned by `PlaybackService` (a `MediaLibraryService`), not
  by a composable, so it survives config changes and powers background
  audio and PiP. Don't move the player into composition.
- **The video tier follows the player view's size** (`ViewportTrackSelection`), so
  Picture in Picture loads less. Don't move that cap into the track selector's
  parameters (`setViewportSize`, `setMaxVideoSize`): changing which tracks a
  selection holds drops the buffer, and the picture froze on every window change.
  iOS has the same rule, the smallest tier that fills the picture
  (`AVPlayerBridge.resolutionCapForPixels`). Capped at the picture's own pixels, an upright iPhone
  got 360p on any link: it draws the video 678 lines high, and 720p is more than that. But
  `LargerTierRoom` allows a tier larger than the picture only while the link has 1.5 times its rate:
  when a link turned slow, AVPlayer otherwise played its buffer out on 720p, fell past 360p to 160p
  and stayed there. It tells `DropoutQualityRestorer` (`highestTier`), which would take the step down
  for a loss and reload.
- **Android Auto runs the app as a media (audio) app, not a parked video app.**
  Android Auto has no parked video category (games only), and Play rejects a
  video app that declares `CAR_LAUNCHER`. `res/xml/automotive_app_desc.xml`
  declares `media`; the car browses `PlaybackService`, which is exported for it.
  `CarLibraryCallback` limits browsing and play-by-media-ID to the app and to
  `ControllerInfo.isTrusted` controllers. The root has two folders, which the
  car shows as tabs. **Feed** (`event:N`) lists only the feed the gallery
  published (`PublishedFeed`) or, on a cold start, the public concerts. With
  neither, it has one row (`CarNote`) that says when the next concert is, if `:server`
  gives a date, and to connect to Discord on the phone. Around that time
  `CarCatalog.lookForDueConcerts` looks for the concert once a minute, as the Concerts page
  does. It must force a refresh, because the catalog keeps a list, an empty one too, for a
  day. Only a changed list makes the car reload.
  Don't say it with an error instead: Android Auto draws an error's message only when the
  session already reads `STATE_ERROR` as it opens the app, so opened from the car's app list
  it showed "No items" (seen on the DHU). It also has to be a fatal error, which takes every
  action off the session. Any row can be tapped, playable or not, and opens as a folder,
  hence the row's own page (`note`), which lists what the feed does.
  **Downloads** (`download:N`) appears only when it has entries. It lists
  completed downloads from the `DownloadCenter` index and plays each one's stored
  rendition URI from the cache, never re-resolving it over the network.
  `CarDownloads` applies the gallery's rule (`visibleIn`): members' downloads
  while `DiscordIdentity` holds an admitted token, the concerts' otherwise.
  Android Auto keeps the lists it loaded for the whole connection, so
  `notifyChanges` tells subscribed browsers to reload a tab whenever the feed,
  the download index or the sign-in changes, or the network returns after an
  empty feed (`networkReturns`). Without it, signing in on the phone or finishing
  a download doesn't reach the car until it reconnects. A hardware play key
  arrives as the app's own controller, so check `carConnected()` too, not only
  `isOwnApp`; a play/pause key with nothing loaded skips `onPlaybackResumption` in
  Media3 1.11.1, hence `onMediaButtonEvent`. Test it with the Desktop Head Unit
  and Android Auto's "Unknown sources" developer setting; a Play build also needs
  the Android Auto form factor opted in.
- **Connected to Android Auto, everything plays audio only.** `CarProjection`
  follows Android Auto's projection state through `CarConnection`, the only
  thing `androidx.car.app:app` is used for (the app declares no
  `CarAppService`). On connect, `CarLibraryCallback.onCarConnected` hands what
  the phone is playing to the car's audio-only item at the same position; while
  connected, an event the phone's screen opens is resolved to that item in
  `onAddMediaItems`. Android Auto takes the audio focus as it connects, which
  pauses the player, so `CarFocusResume` plays on after a focus-loss pause within
  5 s of the connection, before or after it, once per connection. The screen
  counts as hidden while connected (`screenSeen`), so it takes its video back
  only once the car is gone and the screen is seen, and it turns off auto-PiP.
- **Disabling the video track does not reach the audio-only tier.** ExoPlayer
  drops audio-only variants from a multivariant playlist that also lists video
  ones (`HlsMediaPeriod`), and with video disabled it goes on loading one of those
  for its muxed audio: the first (720p in the synthesized ladder) if video was off
  from the start, or whichever adaptation picks if it was turned off mid-play. To
  download only audio, play the `_aac` rendition's chunklist as its own playlist.
  The car does (`carPlaybackUri()`), and the phone's item is swapped to it while the
  player activity is stopped (PiP counts as visible), then back to a freshly resolved
  ladder on return. Track disabling is left only as the fallback for items with no
  ladder, such as downloads.
- **The service owns that swap, not the player screen.** The screen only publishes its
  item and whether it can be seen (`BackgroundAudioPolicy` → `PlayerScreenStream`);
  `PlaybackService` follows that (`followPlayerScreen`). Android may destroy a stopped
  activity inside the 5 s grace period, and a swap run from its composition went with
  it, leaving the ladder downloading video for nobody. A disposed screen counts as
  hidden, and closing the player clears the holder.
- **On Android, judge "watching live" by `livePositionMs()`, never by the end of the window**
  (`LiveEdge.kt`). Media3 plays a live event about 12 s before the end, so a rule of "within
  3 s of the end" never applied, and every swap and outage left the viewer further behind.
  `resumePositionMs` takes a live viewer back to live when the ladder returns. The way to the
  audio keeps the position (`audioPositionMs`), because the `_aac` playlist runs about 6 s
  behind the video's and its own live position would repeat what was just heard.
  `Player.keepLive()` does the same after a lost connection, on the service's player, so it
  covers the phone, a hidden screen and the car. Whether a viewer counts as live is
  `LiveEdgeKeeper`'s rule in `commonMain`, shared with iOS (6 s, `LIVE_THRESHOLD_SECONDS`);
  `LiveEdge.kt` keeps only what is Media3's: the live position, spotting an outage, the seek. Someone who went back or paused keeps their
  place. A link that is only slow is left alone, as jumping ahead would cost it its buffer.
- **A live viewer who is behind is told so, on both platforms.** `BehindLive` (`commonMain`)
  measures as `LiveEdgeKeeper` does, from `livePositionMs()` on Android and the seekable end
  on iOS: past 15 s behind, "45 s behind · Jump to live" shows until the viewer is back
  within 6 s. The number moves with the edge's steps, not between them, where it would tick
  down and jump back with every refresh of the playlist. The pill (`BehindLiveLabel`) is
  drawn while the controls are hidden, at the bottom centre, or the top centre while
  captions are on, and never in PiP or over an error; while the controls are up, their Jump
  to live button says it. Android XR's controls never hide, so there only the button does.
  Nothing jumps by itself after a slow link: the viewer decides. Don't measure the 15 s
  from the end of the window, which Media3 keeps 12 s ahead of its live position (#224's
  "30 to 35 s behind" was 18 to 23 s behind the live position).
- **iOS playback is owned by `IosPlaybackEngine`, not by a composable.** It plays one stream
  at a time through an `IosPlayback`, which holds the `AVPlayerBridge` and everything that
  keeps it going: recovery, return to live, tier recovery, the background swap, Picture in
  Picture. The player screen only draws it. Playback ends when the last screen showing it is
  disposed, not only by the close button, and a view that goes must not empty the player.
  Pause and play through `IosPlayback`, never the bridge, or `GiveUpRecovery` starts a stream
  again that the viewer paused on the lock screen. `NowPlayingPublisher` feeds the lock
  screen, Control Center and later CarPlay from the engine's state; the rules are in
  `NowPlaying.kt` in `commonMain`. A live event gets no length and no seeking there, as
  AVPlayer gives it no duration.
- **iOS makes the same swap in `IosPlayback`**, whenever nobody can see the video:
  5 s after the app goes to the background, unless Picture in Picture shows the
  video, `AVPlayerBridge.enterAudioOnly` plays the `_aac` chunklist from the same position
  (or the live edge, as above), and coming back reloads a freshly resolved ladder.
  AVPlayer doesn't pick the ladder's audio-only tier by itself just because nobody
  watches. While audio only, `play` and `reloadWithLadder` reload the audio item, so the
  give-up recovery keeps working. The sound lasts until the swap only because the bridge sets
  `audiovisualBackgroundPlaybackPolicy` to `continuesIfPossible`: with the default, iOS 27
  pauses a player with video a second after the app leaves the screen, and iOS 26.5 doesn't.
  Test background sound on both.
- **Measure downloads with the meter, not with `rate` samples read by hand.**
  `-PplaybackMeter=true` makes a release build log what playback downloads
  (`PlaybackMeter`), and `tools/meter.sh` turns that into a rate per state. Without
  the property R8 removes the meter. One sample misleads: the player fills its buffer
  in a burst as it starts, and on a low-RAM phone, or a build from before #162, it
  goes on loading in bursts, so the same 1.1 Mbps stream can read 0 or 6000 kbps. The
  script leaves the opening burst out, and measures from one refill to another where
  there are refills. The meter also logs each stall (`stall` lines: the wait for media
  after the item has played, not the one as it opens or after a seek), and the script
  prints each run's stalls and frozen seconds. The meter's lines must never carry a URI.
- Captions never run for car playback: `CarLibraryCallback` closes the caption
  stream when a car starts an item or the phone connects, and the Android player
  passes `active = false` to `rememberCaptionController` while its activity is
  stopped or the phone is connected to Android Auto.
- **Android XR has its own player layout, in Full Space only.**
  `ExoPlayerScreen` (`Platform.android.kt`) hands off to `SpatialPlayerLayout`
  (`XrPlayerLayout.kt`) while
  `LocalSpatialCapabilities.current.isSpatialUiEnabled` is true: video in a
  `SpatialPanel`, `PlayerControlsOverlay` in an `Orbiter`, captions in a side
  panel. The controls are one `controlsOverlay` lambda shared by both layouts, so
  a change to them reaches both. `XrSpaceToggle` draws nothing without an XR
  session. Spatial offsets are y-up: a gap *below* a panel is a negative `y`.
  A `Subspace` holds its content to the recommended content box, so panels side
  by side must fit it together, or the last one is squeezed.
  Open panels and Orbiters with `ReleasingSpatialPanel` and `ReleasingOrbiter`,
  never the library's own `SpatialPanel` and `Orbiter`: an Orbiter inside a panel
  otherwise keeps both windows, and their running content, alive after they close
  (see `SpatialContentHost`).
  Check XR changes in the Android XR emulator (setup in `docs/android-xr.md`);
  CI only compiles them.
- Captions run on Soniox only. Deepgram code still compiles, but nothing renders
  `CaptionProviderButton`. Re-enabling it would also mean updating
  `docs/privacy/`, which names Soniox alone.
- Changing what the app sends where (audio, tokens, identifiers) means updating
  the privacy policy in `docs/privacy/index.html`, the page Google Play and the
  App Store link to.
- **On the web, a paused hls.js player goes on downloading**, by default until it holds 10
  minutes: a gallery tile loaded 300 segments (22 MB) for one still, and again for every step
  of a scroll. Give a player that only shows a frame `maxMaxBufferLength: 1`, as the tiles and
  the scrub previews do. That doesn't stop a live stream's playlist from being loaded every few
  seconds: call `stopLoad()` once the frame is there, or `destroy()` when nobody needs the
  player any more, as the tiles do. The scrub previews' frames stay in IndexedDB for good, hence `pictureKey`.
- **On the web, a scrub preview is downloaded only where the link has room beside the video**:
  600 kbps over the tier hls.js loads (`ScrubPreviewGate`). The rule iOS has, "not on the
  lowest tier", let them through at 1200 kbps, where 720p leaves nearly nothing: three drags
  stopped the video for 1.6 s, cost it 720p and brought no picture. So on a slow link the web
  shows only frames it has saved. Each drag gets a preview player of its own, gone when the
  slider is let go. Test with a 200 kB playlist, as a concert of hours has: it costs more than
  the frame.
- **In Safari, seek a paused hls.js player into a segment, not to its edge.** The data may start
  some 20 ms after the segment's time in the playlist. Chrome ends a seek to that time all the
  same, Safari now and then never does, and hls.js only helps a video that is playing. The scrub
  previews step in by themselves (`WasmPreviewFrameEngine.kt`). It took rests of 3 s on the
  slider to see it, once in about eight, so test in the iPhone Simulator's Safari too.
- **On the web, don't lay a picture over the canvas: copy it, and let Compose draw it.** Nothing
  on the canvas shows through HTML on top of it. The gallery's stills were `<video>`s there, and
  hid the LIVE badge, and the Back and Sign out buttons when a tile was under them (#253).
  `loadGalleryStill` copies the frame. The copy needs `crossOrigin` set where the browser plays
  the stream itself (Safari on an iPhone before iOS 17.1).
- **HTML laid over the web canvas is placed in CSS pixels, and Compose measures in device
  pixels.** Divide by `LocalDensity.current.density`, as the player's video and its scrub previews
  do. Without it things look right on a 1x screen only: the gallery's stills, when they were HTML,
  came out three times too big on an iPhone. Check at a pixel ratio of 2 or 3.
- **The web landing page links the stores and the privacy policy.** `AppLinks.kt`
  holds the App Store, Google Play and privacy policy URLs; `showsAppLinks` is
  true only on wasm, since store builds are already installed from those stores.
  The store links are the stores' official badges (`composeResources/drawable/
  app_store_badge.xml` and `google_play_badge.png`), drawn unmodified at 40 dp
  with a quarter-height clear space, App Store first; don't recolour, crop or
  redraw them. Android loads no Compose resources, so its badge painters are
  blank stand-ins for the host tests. If one of those URLs changes, change it in
  the README too.
- **On the web, a hidden tab keeps its quality, and hls.js numbers the tiers its own way.** It
  drops the audio-only tier next to video ones and sorts the rest from lowest to highest, so
  an index into the app's ladder picks the wrong tier or none: that stopped every video whose
  tab was hidden (#245). Find a level with `hlsLevelOfHeight`. Don't shrink the buffer of a
  hidden tab to save data either. Chrome runs the timers of one it takes for silent about once
  a minute, and a 15 s buffer ran dry in between. Test with a tab that is really hidden, for
  minutes: Playwright keeps every page visible, so drive Chrome over DevTools and open a second
  tab with `Target.activateTarget`.
- Gradle comments in this repo explain *why* a setting exists, usually with the
  failure it prevents. Read them before changing a setting, and write new ones
  the same way.

## Commits and PRs

- Commit titles use a short conventional prefix where one fits, such as
  `build(deps):`, `fix(android):`, `feat(ios):`, `docs:`, or a plain sentence
  saying what changed.
- PR descriptions are prose. They cover what was wrong, why the fix is right,
  and what was actually verified (device, build type, tests). Say what wasn't
  verified, too.
