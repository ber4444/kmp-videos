# Google Play screenshots

The Play Console counterpart of the *Screenshots* section in
[app-store-release-notes.md](app-store-release-notes.md#screenshots). The set
itself is in [`store-screenshots/android/`](../store-screenshots/android/).

## What the Play Console asks for

As the store listing page stated it in December 2026. Every set takes PNG or JPEG,
and every image must be **exactly 16:9 or 9:16**:

| Set | Size limits | Count |
|---|---|---|
| Phone | 320–3,840 px per side, 8 MB | 2–8; at least 4 at 1,080 px or more per side to be eligible for promotion |
| 7-inch tablet | 320–3,840 px per side, 8 MB | up to 8 |
| 10-inch tablet | 1,080–7,680 px per side, 8 MB | up to 8 |
| Desktop | 1,080–7,680 px per side, 8 MB | 4–8 |
| Android XR | 720–7,680 px per side, 15 MB | 4–8 |

The **feature graphic** (1,024 × 500) is a separate, already uploaded asset.

The exact-ratio rule is the one that bites. Current phones are about 20:9, so a
screenshot straight off a real phone (a Pixel 7a's 1080 × 2400, say) is rejected.
The set here was shot on emulators whose screens are 16:9 to begin with, so nothing
is cropped or padded.

## What the listing ships with

The same two subjects as the App Store set: the landing page, and the public concert
(*Baroque Concert, December 13*) paused at **37:57**. The concert is the screen a new
user reaches without an account, so it shows only what anyone installing the app can
see. Each device has four files: the landing page, the concert in portrait with the
controls up, then landscape with the controls up and with them hidden.

| Folder | Emulator screen | Play set |
|---|---|---|
| `phone/` | 1080 × 1920, 411 dp wide | Phone (four shots at 1,080 px or more, so eligible for promotion) |
| `tablet-7/` | 1080 × 1920, 617 dp wide | 7-inch tablet |
| `tablet-10/` | 1440 × 2560, 720 dp wide | 10-inch tablet |

Unlike the iOS player, the Android player draws on black. A 16:9 screen also holds
the 16:9 video edge to edge in landscape, so no pinch-to-fill version is needed.
Desktop and Android XR are not shot.

## Reshooting

1. **Create the emulators** on the API 37 Play image
   (`system-images;android-37.0;google_apis_playstore_ps16k;arm64-v8a`). Create each
   AVD with `avdmanager` from the base device below, then set its `config.ini`:
   `hw.lcd.width`, `hw.lcd.height` and `hw.lcd.density` as listed, a matching
   `skin.name`, and `showDeviceFrame=no`.

   | AVD | Base device | Width × height | Density |
   |---|---|---|---|
   | `Play_Phone_16x9` | `medium_phone` | 1080 × 1920 | 420 |
   | `Play_Tablet7_16x9` | `medium_tablet` | 1080 × 1920 | 280 |
   | `Play_Tablet10_16x9` | `medium_tablet` | 1440 × 2560 | 320 |

2. **Boot with `-feature -HardwareDecoder`.** On this image the emulator's
   host-backed H.264 decoder (`c2.goldfish.h264.decoder`) fails every concert with
   `ERROR_CODE_DECODING_FAILED`, whether or not the emulator has a window. With the
   feature off, the image falls back to its software decoder and plays normally.
3. **If `adb devices` says `unauthorized`**, restart the adb server
   (`adb kill-server`). A server started before `~/.android/adbkey` was last
   regenerated keeps signing with the old key, and a Play image trusts only the
   current one.
4. **Fake the status bar with demo mode** once the system UI is up:
   `adb shell settings put global sysui_demo_allowed 1`, then
   `am broadcast -a com.android.systemui.demo` with `-e command enter`, then
   `clock -e hhmm 0941`, `battery -e level 100 -e plugged false`,
   `network -e wifi show -e level 4`, `network -e mobile hide` and
   `notifications -e visible false`. Check that the clock reads 9:41 before
   shooting. On a freshly booted tablet the setting can still read 0 afterwards, and
   the broadcasts then do nothing.
5. **Clear the first-boot notifications** from the shade with *Clear all*. On a
   tablet, demo mode leaves their icons in the status bar: keyboard configured,
   keyboard tutorial, *Set a screen lock*, Play Protect.
6. **Reach 37:57.** Dismiss the one-time *Viewing full screen* hint, show the
   controls, pause, then tap the seek bar. ExoPlayer seeks to the exact position, so
   one tap at the right fraction is enough: 37:57 of 1:19:53 is 0.4752 of the way
   from the thumb's leftmost to its rightmost position. Read both ends off a
   screenshot of that device.
7. **Rotate** with `settings put system accelerometer_rotation 0` and
   `settings put system user_rotation 1`. Playback stays paused on the same frame.
8. **Capture** with `adb exec-out screencap -p > file.png`, which writes the
   screen's native resolution. The set is then converted with
   `sips -s format jpeg -s formatOptions 95`. Play accepts PNG, but the JPEGs are
   under a megabyte each.
