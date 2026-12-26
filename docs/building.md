# Building and releasing

The everyday commands are in [CLAUDE.md](../CLAUDE.md#commands). This page covers release builds,
signing, and the store pipeline.

## Android

The app runs on Android 7.0+ (`minSdk = 24`, set once in `build-logic`'s `ApolloBuild` for
`:androidApp`, `:composeApp` and `:mediakit`, because current androidx no longer supports API 23). It compiles against API 37.2 and
targets API 37.

### Release signing

Release builds are signed with the Play upload key, which lives outside the repository. Create
`~/key.properties` pointing at your keystore:

```properties
storeFile=/absolute/path/to/upload-keystore.jks
storePassword=...
keyAlias=upload
keyPassword=...
```

`androidApp/build.gradle.kts` reads that file and wires it into the `release` build type. Without it
(a fresh clone, or CI), release falls back to the debug key, which installs locally but which Play
rejects on upload.

```bash
./gradlew :androidApp:bundleRelease   # AAB in androidApp/build/outputs/bundle/release/
```

Release builds run R8 with resource shrinking. `androidApp/proguard-rules.pro` deliberately keeps no
package wholesale: the libraries ship their own consumer rules, and AGP keeps every component in the
manifest. Restating those as blanket `-keep` rules only hides classes from R8; dropping them took the
release AAB from 10.29 MB to 7.98 MB.

### Foreground services and notifications

The app runs two foreground services, both declared in `androidApp/src/main/AndroidManifest.xml` and
to Google Play:

| Service | Type | Purpose |
| --- | --- | --- |
| `PlaybackService` | `mediaPlayback` | Keeps ExoPlayer and the `MediaSession` alive for background audio, lock-screen controls and PiP; exported so Android Auto can browse and control it |
| `DownloadsService` | `dataSync` | Runs user-initiated offline downloads to completion with a progress notification |

`MainActivity` requests `POST_NOTIFICATIONS` (a runtime permission from API 33) at launch. Denying it
breaks neither playback nor downloads, but the system drops both services' notifications: no
lock-screen controls and no download progress. Android 15 caps a `dataSync` service at 6 hours per
24 ([#142](https://github.com/ber4444/kmp-videos/issues/142)).

## iOS

The app runs on iOS 16.0+ (`deploymentTarget` in [`iosApp/project.yml`](../iosApp/project.yml)). The
SwiftUI host in `iosApp/` is generated from `project.yml` by `xcodegen` and links a prebuilt
`ComposeApp.framework`.

For a physical device or an App Store archive, build the release framework and target `iphoneos`:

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

`project.yml` picks the framework through build settings
(`KOTLIN_TARGET[sdk=iphoneos*] = iosArm64`, `KOTLIN_FRAMEWORK_BUILD_TYPE[config=Release] = release`),
so no path needs switching by hand. [app-store-release-notes.md](app-store-release-notes.md) covers
the local `ExportOptions.plist` and the App Store Connect side.

Because Xcode links a prebuilt framework, two Gradle-side workarounds keep it working, and neither
adds a step: Compose resources are assembled by the framework link and copied by a build phase, and
`AVPlayerBridge.m` is compiled to bitcode and injected into the cinterop klib. [CLAUDE.md](../CLAUDE.md)
explains both.

## Codemagic

Store builds run on [Codemagic](https://codemagic.io/) from [`codemagic.yaml`](../codemagic.yaml):

| Workflow | Builds | Ships to | Runs |
| --- | --- | --- | --- |
| `android-release` | `:androidApp:bundleRelease`, signed with the Play upload key | Google Play, `internal` track (`GOOGLE_PLAY_TRACK` changes it) | Weekly |
| `ios-release` | Release framework, `xcodegen`, archive, IPA | TestFlight, *Internal Testing* group | Weekly |

Codemagic has no schedule syntax in the YAML, so the weekly runs are set in the dashboard's
*Scheduled builds* tab: one schedule per workflow, branch `main`, a weekday and a UTC time. Both
currently run Sundays at 22:00 PST (06:00 UTC Monday). Merging to `main` doesn't ship anything; to
release between weekly runs, use *Start new build* on the workflow. Neither workflow has a push
trigger, and the app has no Codemagic webhook, which a push trigger would also need.

Neither workflow needs a version bump between runs. Each asks its store for the highest build number
it holds and ships that plus one: Android through `-PversionCode=` (the value in
`androidApp/build.gradle.kts` is only the floor for local builds), iOS through
`CURRENT_PROJECT_VERSION`, which `project.yml` wires into `CFBundleVersion`. The user-visible versions
(`versionName`, `MARKETING_VERSION`) are still bumped by hand.

The workflows depend on this dashboard-side configuration:

- **App Store Connect API key**, linked as an integration named "Apollo Videos". It also looks up the
  next build number. The app's numeric Apple ID is resolved from the bundle id, or set `APP_APPLE_ID`
  in `app_secrets` to skip that.
- **Environment group `app_secrets`**: `SONIOX_TOKEN_URL` and `DISCORD_CLIENT_ID`. Both workflows
  refuse to build without `DISCORD_CLIENT_ID`, because an empty value ships with the Apollo gate
  disabled. Provider keys, stream hosts and the guild id don't belong here: these values ship in
  `Info.plist` and `BuildConfig` in cleartext, so they are `fly secrets` on `:server`.
- **Environment group `google_play`**: `GOOGLE_PLAY_SERVICE_ACCOUNT_CREDENTIALS` (marked *Secret*),
  the JSON key of a Play Console service account with release permission on the app. Play requires an
  app's very first bundle to be uploaded by hand; after that the workflow publishes on its own.
- **Android keystore**: the Play upload keystore, uploaded under *Team settings → Code signing
  identities → Android* with the reference name `ics` (`android_signing` in `codemagic.yaml`). The
  workflow writes it into `~/key.properties`, the same file a developer machine uses.

iOS signing is automatic: the workflow calls `app-store-connect fetch-signing-files` on every build.

## Web

```bash
./gradlew wasmJsBrowserDistribution   # serve composeApp/build/dist/wasmJs/productionExecutable/
```

[`fly-deploy.yml`](../.github/workflows/fly-deploy.yml) deploys the web app and the token server to
Fly.io every Monday at 06:23 UTC (Sunday 22:23 in California), or from the Actions tab with *Run
workflow*. The two tokens and the variable it needs are listed at the top of the file. By hand, it's
`tools/deploy_web.sh` and `fly deploy --config server/fly.toml`.

## CI and published pages

[`build.yml`](../.github/workflows/build.yml) builds Android and wasm, runs the unit tests,
`:mediakit:apiCheck` and the server tests (the Kover coverage step is off until Kover supports KMP on
AGP 9), and on `main` publishes the Dokka API docs and the
[privacy policy](https://ber4444.github.io/kmp-videos/privacy/) (from [`docs/privacy/`](privacy/)) to
GitHub Pages. [`codeql.yml`](../.github/workflows/codeql.yml) runs code scanning, and
[`dependabot.yml`](../.github/dependabot.yml) keeps dependencies current.
