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

## Store releases on GitHub Actions

Store builds run on GitHub Actions, as in compose-multiplatform-chess. Codemagic is no longer used.

| Workflow | What it does | Where or when |
| --- | --- | --- |
| [`app-release.yml`](../.github/workflows/app-release.yml) | Picks the version, calls the two below, tags the release | Mondays 06:23 UTC (Sunday 22:23 in California), or *Run workflow* |
| [`android-play-internal.yml`](../.github/workflows/android-play-internal.yml) | `:androidApp:bundleRelease`, signed with the Play upload key | Google Play, `internal` track, as a completed release |
| [`ios-testflight.yml`](../.github/workflows/ios-testflight.yml) | Release framework, `xcodegen`, archive, IPA | TestFlight, whose *Internal Testing* group gets every build by itself |

Merging to `main` doesn't ship anything. To release between weekly runs, run *App release* from the
Actions tab. A scheduled run on a commit that is already tagged ships nothing. The two store
workflows can also be run on their own: they reuse the newest tag's version, with a new build number,
and make no tag. On iOS that upload is refused once Apple has approved that version (App Store
Connect closes an approved version to new builds), so ship through *App release* instead. Each store workflow gets a build-only run (nothing uploaded) on a pull request that
changes it, and *App release* plans the version on a pull request that changes it or
`tools/release/`.

While an update of the app stands rejected, Google Play takes no upload that would go to review by
itself. The Android workflow then uploads with the changes held back, and warns about it in the run.
Send them for review in Play Console under *Publishing overview*, after checking what else is waiting
there: it may include the rejected update. Once Play sends changes to review by itself again, so does
the workflow.

### Version names, build numbers and GitHub releases

The user-visible version name comes from the release tags. *App release* takes the newest
`vMAJOR.MINOR.PATCH` tag and bumps its minor part (`tools/release/app_version.py`; *Run workflow*
offers `patch` and `major` too). Before the first tag it starts from `1.4.0`, the version both stores
had (#254 set Android and iOS to 1.4), so the first tagged release is `1.5.0` on both stores. The version reaches:

- **Android** `versionName`, through `-PappVersionName` (local default `appVersionName` in
  `gradle.properties`).
- **iOS** `MARKETING_VERSION` (`CFBundleShortVersionString`), through the archive's xcargs (local
  default in `project.yml`).

Build numbers need no bump either. Each store workflow asks its store for the highest build number it
holds and ships that plus one: Android through `-PversionCode=` (the value in
`androidApp/build.gradle.kts` is only the floor for local builds), iOS through
`CURRENT_PROJECT_VERSION`, which `project.yml` wires into `CFBundleVersion`.

Once at least one store accepted its upload, *App release* tags the commit `v<version>` and publishes
a [GitHub release](https://github.com/ber4444/kmp-videos/releases) with a row per store (build number
and result) and GitHub's generated notes since the previous release. If both uploads fail, nothing is
tagged and the next run retries the same version name. Local builds report `1.4` from
`gradle.properties` and `project.yml`; neither is bumped by hand.

### One-time setup

In the repository's *Settings → Secrets and variables → Actions*:

| Name | Kind | What it is |
| --- | --- | --- |
| `ANDROID_UPLOAD_KEYSTORE_BASE64` | Secret | The Play upload keystore (Codemagic's `ics`), base64-encoded: `base64 -i upload.keystore` |
| `ANDROID_UPLOAD_KEYSTORE_PASSWORD`, `ANDROID_UPLOAD_KEY_ALIAS`, `ANDROID_UPLOAD_KEY_PASSWORD` | Secrets | Its passwords and alias, as in `~/key.properties` |
| `GOOGLE_PLAY_SERVICE_ACCOUNT_CREDENTIALS` | Secret | The JSON key of a Play Console service account that can release to Internal testing for this app |
| `APP_STORE_CONNECT_ISSUER_ID`, `APP_STORE_CONNECT_KEY_IDENTIFIER`, `APP_STORE_CONNECT_PRIVATE_KEY` | Secrets | An App Store Connect API key with the *App Manager* role (the `.p8` file's contents for the private key) |
| `IOS_CERTIFICATE_PRIVATE_KEY` | Secret | An RSA private key for the Apple Distribution certificate (below) |
| `DISCORD_CLIENT_ID` | Variable | Required for an upload: an empty value ships with the Apollo gate disabled |
| `SONIOX_TOKEN_URL` | Variable | Optional |

`DISCORD_CLIENT_ID` and `SONIOX_TOKEN_URL` are variables, not secrets, because they ship in
`Info.plist` and `BuildConfig` in cleartext. Provider keys, stream hosts and the guild id don't belong
here: they are `fly secrets` on `:server`.

iOS signing is automatic: the workflow calls `app-store-connect fetch-signing-files --create` on every
build. Codemagic's distribution certificate belongs to a private key only Codemagic holds, so the
first run creates a new Apple Distribution certificate for `IOS_CERTIFICATE_PRIVATE_KEY` (Apple caps
the number per team). If compose-multiplatform-chess is on the same Apple team, its
`MAC_CERTIFICATE_PRIVATE_KEY` value can be reused here, so both apps share its certificate. Otherwise
make a new key with `openssl genrsa 2048`.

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
