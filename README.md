# Apollo Videos

A Compose Multiplatform (Android, iOS, wasmJs) app for live and recorded HLS event streams, built on
Media3/ExoPlayer on Android and AVPlayer on iOS, with a standalone KMP playback SDK
([`:mediakit`](mediakit/README.md)).

Live on [the App Store](https://apps.apple.com/us/app/apollo-videos/id6807100352),
[Google Play](https://play.google.com/store/apps/details?id=com.livingpresence.inner.circle.squared)
and [the web](https://apollo-videos-web.fly.dev).
Read about it: [Live, translated captions on mobile video](https://medium.com/proandroiddev/live-translated-captions-on-mobile-video-73adcc6e0111) (ProAndroidDev).

## Features

- **Public concerts or Discord sign-in.** *Concerts* plays public videos with no account. *Connect to
  Discord* opens the Apollo member feed after `:server` confirms membership (OAuth2 with PKCE).
- **Adaptive streaming.** Client-side ABR synthesized from four sibling renditions, of which the
  server advertises only one, with the quality capped to the size of the surface.
- **Live and recorded playback.** Live or VOD is inferred from the playlist. Live events get a LIVE
  badge. On Android and the web the seek bar follows the growing Wowza nDVR window. On Android and
  iOS a viewer more than 15 s behind is told how far, with a button back to live.
- **Live, translated captions** in English or any of 22 languages, translated in-band by Soniox from
  the same English audio. While captions are on, the *media's* audio goes to Soniox; the app has no
  microphone permission. The chosen language carries over to later videos and launches, and an
  install that has never chosen one starts in the device's language when Soniox covers it.
  Concerts never caption. Why cloud and not on-device:
  [ADR 0001](docs/adr/0001-cloud-streaming-asr-for-live-captions.md).
- **Gestures.** On Android, double-tap a side to skip and hold for 2× speed. On Android and iOS,
  pinch to zoom up to 4× and pan.
- **Thumbnails and scrub previews** from an ExoPlayer frame engine on Android and AVPlayer on iOS,
  not one player per tile.
- **Offline downloads** of recorded events: WorkManager on Android, into a cache that playback also
  reads, and `AVAssetDownloadURLSession` on iOS.
- **Presentation.** Light and dark themes. Horizontal and vertical (9:16) video is fitted to the
  screen without cropping or stretching.
- **Background audio and picture-in-picture.** On Android and iOS, background playback drops to the
  audio-only tier.
- **Android Auto**, as an audio app: the feed and the phone's downloads, audio only.
- **Android XR**: a spatial player in Full Space ([docs/android-xr.md](docs/android-xr.md)).
- **Remotely curated extras**: a plain-text manifest that `:server` issues per account, so editing
  the feed needs no release.

| Feature | Android | iOS | Web (Wasm) |
| :--- | :---: | :---: | :---: |
| Live and translated captions (Soniox, keys minted by `:server`) | ✅ | ✅ | ✅ |
| ABR ladder synthesis and viewport-aware ABR | ✅ | ✅ | ✅ |
| Scrub frame previews | ✅ | ✅ | ✅ |
| Seek bar on live events (the nDVR window) | ✅ | ❌ | ✅ |
| Jump to live | ✅ | ✅ | ❌ |
| Pillarboxing and orientation handling | ✅ | ✅ | ✅ |
| Background audio (audio-only tier) | ✅ | ✅ | ❌ |
| Picture-in-picture | ✅ | ✅ | ✅ |
| Remote extras manifest | ✅ | ✅ | ✅ |
| Offline HLS downloads | ✅ | ✅ | ❌ |
| Preview disk cache | ✅ | ✅ | ✅ |
| Memory governor (OOM prevention in PiP and background) | ✅ | ❌ | ❌ |

## Building

JDK 21. Copy `secrets.properties.example` to `secrets.properties`; both of its keys may stay empty
([configuration](docs/configuration.md)).

```bash
./gradlew installDebug                                        # Android
./gradlew :composeApp:linkDebugFrameworkIosSimulatorArm64     # iOS framework, then:
cd iosApp && xcodegen generate                                # open ICSApp.xcodeproj
./gradlew wasmJsBrowserDevelopmentRun                         # web
```

[CLAUDE.md](CLAUDE.md#commands) lists every build and test command and what CI runs.
[docs/building.md](docs/building.md) covers release signing, store builds and Codemagic.

## Modules

| Module | What it is |
| --- | --- |
| `:androidApp` | Android application: `MainActivity`, manifest, signing |
| `:composeApp` | All app UI and platform integrations (`commonMain`, `androidMain`, `iosMain`, `wasmJsMain`) |
| `:mediakit` | The pure-Kotlin playback SDK: HLS parsing, ladder synthesis, rendition probing ([README](mediakit/README.md)) |
| `:server` | The token and feed-policy service on Fly.io ([README](server/README.md)) |
| `iosApp/` | The SwiftUI host, generated from [`project.yml`](iosApp/project.yml) |
| `eval/` | The caption-provider eval harness ([README](eval/README.md)) |
| `e2e/` | A Playwright smoke test for the wasm build |

## Documentation

- [Configuration](docs/configuration.md): `secrets.properties`, the feed's sources, the Discord application
- [Building and releasing](docs/building.md), [App Store release notes](docs/app-store-release-notes.md), [TestFlight review notes](docs/testflight-review-notes.md)
- [Android XR](docs/android-xr.md)
- [ADR 0001: cloud streaming ASR for live captions](docs/adr/0001-cloud-streaming-asr-for-live-captions.md)
- Caption evals: [harness and methodology](eval/README.md), [current scorecard](eval/snapshots/v5/scorecard.md), [2026 vendor refresh](eval/VENDOR_REFRESH_2026.md) and [its measurements](eval/VENDOR_REFRESH_RESULTS_2026.md), [native ASR helpers](eval/native/README.md)
- Plans: [live captions](docs/live-captions-plan.md), [CarPlay](docs/carplay-plan.md), [X sign-in](docs/x-login-plan.md) (not started). Open work is tracked in [issues](https://github.com/ber4444/kmp-videos/issues)
- CI and releases: [`build.yml`](.github/workflows/build.yml), [`codeql.yml`](.github/workflows/codeql.yml), [`codemagic.yaml`](codemagic.yaml)

## Privacy

[Privacy policy](https://ber4444.github.io/kmp-videos/privacy/), published from
[`docs/privacy/`](docs/privacy/). The app has no analytics, crash reporting or advertising. The one
service the developer runs, [`:server`](server/README.md), checks Discord membership, issues the
member feed's addresses, serves the public concerts, and mints a short-lived Soniox key when captions
are on. It receives no audio.
