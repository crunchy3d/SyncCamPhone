# SyncCamPhone

Synchronised (genlocked) stereo photos and videos with two (or more) Android phones.

One phone is the **CONTROL** phone; the other phones are **camera phones** that follow it. The phones share
a common clock over Wi-Fi and take each photo, and record each video frame, at the same moment. The left and
right files can then be combined into 3D photos or videos with any stereo software (for example with
[StereoMate](https://github.com/crunchy3d/StereoMate/)).

How exact is it? The green **SYNC ±N µs** on the screen is the app's own estimate, including its uncertainty.
Measured with a fast LED, two phones of the same model are usually about 0.2-0.35 ms apart, because Wi-Fi
messages do not take exactly the same time in both directions; with this asymmetry measured and entered
(SYSTEM > LED test), about ±0.05 ms was reached. Both are far below one video frame (33 ms).

![Two Pixel 10 Pro on a stereo bar with a green SYNC](docs/synched_phones_10pro.jpg)

*Two Pixel 10 Pro on a stereo bar (left: CONTROL + CAMERA, right: CAMERA). The green line is the leveller.*

![CONTROL phone in photo mode](docs/screenshot.jpg)

## Features

- **Stereo photos**: **JPEG**, optionally with the camera's raw **DNG**, with the same exposure, white balance
  and focus on all phones
- **HDR+**: 3 to 15 frames of the same exposure from around the press, merged on the phone's graphics chip into
  one photo with less noise and more detail in the bright and dark parts; moving objects come from one frame,
  so they stay sharp; in low light a few longer frames are added (tripod, or handheld with lens stabilisation)
- **Astro**: long exposure series (up to 16 s frames) on a tripod, all phones starting within about 1 ms
- **DNG** files losslessly compressed, with the app's JPEG as preview and the colour data for raw editors
- **Self-timer** and **Time-lapse** (exposure locked, smoothed, or keeping the shutter time)
- **Leveller**: a horizon line and the tilt of each phone on its screen, with the left - right difference
- A shot is taken only when all phones are in sync (it waits up to 8 s)
- **Stereo video** up to 4K, frame-locked between the phones, with sound; VBR or CBR; a lost camera frame is
  reported (or optionally filled), so both eyes keep the same frame count
- **Viewer**: swipe through the photos and videos of each phone, with zoom and video playback
- **Troubleshooting tests** for other phone models (Probe, Long-frame test, LED test)
- **Anti-flicker** (50 / 60 Hz) against stripes under mains lamps, in photos and videos
- **Lenses**: main, ultra-wide, telephoto and front camera, and both main lenses of the Xreal Beam Pro, chosen
  on the CONTROL phone
- **Shutter buttons**: a Bluetooth selfie remote, a keyboard or a foot pedal can release all phones
  (Settings > SYSTEM > Hardware keys as shutter)
- **MONO** mode for a single phone
- **Reset & backup**: save, load and reset the settings and the calibrations of each phone as text files
  (Settings > SYSTEM); the timestamp and sound offsets are kept per phone
- **Remote trigger** (experimental, full version only): presses the shutter of Google Camera, Blackmagic
  Camera or other camera apps on all phones at the same moment

## Phones

Tested with **Google Pixel 7a**, **Pixel 10 Pro**, **Pixel 4** and **Xreal Beam Pro** (left or right
lens). Two phones of the same model give the best stereo pairs. Different models are synchronised as well (tested:
Pixel 4 with Xreal Beam Pro), but their lenses differ and the brightness of the two pictures can differ
considerably. SyncCamPhone needs **Android 10** or newer. Other phones may work if their camera allows manual frame
timing - **Probe (camera tests) -> Timing test** in the app tells you.

## Download and install

1. Download `SyncCamPhone_V0_211.apk` from the [Releases](../../releases) page on each phone.
2. Download it with **Chrome** and open it from Chrome's download message; allow Chrome to "install unknown
   apps" when Android asks. (Opening the APK in Files by Google or Firefox may end with "The app wasn't
   installed" on some phones.)
3. Start **SyncCamPhone** and allow camera, microphone and photos access.

**Or install from a PC over USB** (useful when the phone refuses the downloaded APK, or for several phones):
download the APK on the PC, open the **[APK Installer (WebUSB)](https://crunchy3d.github.io/webusb-apk-installer/)**
(by the same authors) in Chrome or Edge, connect the phone with a USB data cable and follow the steps on the page (it explains how to
turn on USB debugging). Nothing needs to be installed on the PC, and the APK goes only to the phone
([source and offline version](https://github.com/crunchy3d/webusb-apk-installer)).

### Two versions

| App | What it is |
|---|---|
| **SyncCamPhone** (this repository) | The full version. |
| **RE_SyncCamPhone** | A restricted version for app stores with stricter rules: no remote trigger and no permission to read photos and videos. At the start it asks once for access to the folder `Download/SyncCamPhone`, so that the file numbers continue. Everything else is the same. |

Both are built from the same source (Gradle flavors `full` and `re`). Both can be installed on the same phone,
but use the same version on all phones of a pair.

Development test versions (newer, but less tested than the releases) are available at
[mega.nz](https://mega.nz/folder/q6BygQKC#CWpQsq2VRka-N665Amcztg).

Read the **[User Manual (PDF)](docs/SyncCamPhone_User_Manual_V0_211_EN.pdf)** before the first use. Also in
[German](docs/SyncCamPhone_User_Manual_V0_211_DE.pdf), [French](docs/SyncCamPhone_User_Manual_V0_211_FR.pdf),
[Dutch](docs/SyncCamPhone_User_Manual_V0_211_NL.pdf), [Slovene](docs/SyncCamPhone_User_Manual_V0_211_SI.pdf),
[Spanish](docs/SyncCamPhone_User_Manual_V0_211_ES.pdf), [Czech](docs/SyncCamPhone_User_Manual_V0_211_CZ.pdf),
[Chinese (Simplified)](docs/SyncCamPhone_User_Manual_V0_211_CN.pdf),
[Japanese](docs/SyncCamPhone_User_Manual_V0_211_JP.pdf) and [Korean](docs/SyncCamPhone_User_Manual_V0_211_KR.pdf)
(the app itself is in English; the manuals keep its button and setting names in English).

What is new since V0.109: [Changes V0.109 to V0.211](docs/Changes_V0_109_to_V0_211.md).

## Quick start

1. On one phone (CONTROL or CAMERA) turn off Wi-Fi and turn on the Wi-Fi hotspot; connect the other
   phones to it. No internet is needed.
2. Start the app on all phones: **CONTROL + CAMERA** on one, **CAMERA** on the other.
3. Choose the camera position (LEFT / RIGHT) and wait for the green **SYNC**.
4. For HDR+ long frames in low light, run Settings > SYSTEM > **Long-frame test** once (all phones).

Photos and videos are saved in `Download/SyncCamPhone` on every phone, with names ending in `-l` / `-r`.

You can also use one **CONTROL only** phone that takes no pictures, together with two (or more) CAMERA
phones: it synchronises and triggers them.

## Building from source

Requirements: Android SDK and JDK 17. The PowerShell script is for Windows; on other systems use
`./gradlew assembleFullDebug assembleReDebug`.

```powershell
.\build.ps1                       # build both versions (app\build\outputs\apk\full\... and ...\re\...)
.\build.ps1 -Install              # build and install the full version on all phones connected with USB debugging
.\build.ps1 -Install -Restricted  # the same with the restricted version
```

The internal application IDs are `com.crunchy3d.synccamphone` (full) and `com.crunchy3d.synccamphone.re`
(restricted). `app/src/main` is the restricted version; `app/src/full` adds the remote trigger services and the
read permissions. `python tools/export_restricted.py <out_dir> <readme.md>` exports the restricted version as a
stand-alone project without flavors (for apps that include SyncCamPhone).

The manual is generated with Python (ReportLab, Pillow): `python docs/manual/make_manual.py`.

## How the sync works

- The phones estimate their clock offsets and drift from UDP round trips (a least-squares fit over the fastest
  exchanges); the Wi-Fi of every phone is kept awake (low-latency lock).
- Each camera phone remembers the clock drift measured against each CONTROL phone (the pieces of the last 10
  minutes combined, kept until the next measurement; the CONTROL phone keeps the opposite value, for a role
  swap). The fit starts from it, so a known pair is in sync within seconds.
- Every camera runs with manual exposure and a fixed frame duration; the frame phase is steered by briefly
  changing `SENSOR_FRAME_DURATION` (as in Google's libsoftwaresync / RecSync), so the frames of all phones
  start at the same time. A rate term trims each camera's own frame period, so cameras whose frames run
  slightly long or short (also other models) stay aligned.
- A photo uses the frame closest to the agreed moment on every phone; the time difference is reported after
  each photo. The shutter waits until all phones are in sync (up to 8 s), otherwise no photo is taken.
- HDR+ long frames: each phone measures once when its long frames start and how long they last (Long-frame
  test), so the long frames of all phones land together.

## Authors

Damir Vrancic and Claude

## License

[MIT](LICENSE) - Copyright (c) 2026 Damir Vrancic
