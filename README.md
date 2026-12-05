# SyncCamPhone

Synchronised (genlocked) stereo photos and videos with two (or more) Android phones.

One phone is the **CONTROL** phone; the other phones are **camera phones** that follow it. The phones share
a common clock over Wi-Fi and take each photo, and record each video frame, at the same moment - typically
within a few hundredths of a millisecond. The left and right files can then be combined into 3D photos or
videos with any stereo software (for example with [StereoMate](https://github.com/crunchy3d/StereoMate/)).

![Two Pixel 7a on a stereo bar, both showing a green SYNC of about 20 µs](docs/synched_phones.jpg)

*Two Pixel 7a on a stereo bar, synchronised within about 20 µs (left: CONTROL + CAMERA, right: CAMERA).*

![CONTROL phone in photo mode](docs/screenshot.jpg)

## Features

- **Stereo photos**: JPEG, RAW (DNG) or both, with the same exposure, white balance and focus on all phones
- **HDR** and automatic **Night** averaging, merged on the phone (GPU)
- **Astro**: long exposure series (up to 16 s frames) on a tripod
- **Time-lapse**: synchronised stereo photos at a fixed interval
- **Stereo video** up to 4K, frame-locked between the phones, with sound; VBR or CBR; a lost camera frame is
  reported (or optionally filled), so both eyes keep the same frame count
- **Viewer**: swipe through the photos and videos of each phone, with zoom and video playback
- **Anti-flicker** (50 / 60 Hz) against stripes under mains lamps, in photos and videos
- **Lenses**: main, ultra-wide, telephoto and front camera, and both main lenses of the Xreal Beam Pro, chosen
  on the CONTROL phone
- **Shutter buttons**: a Bluetooth selfie remote, a keyboard or a foot pedal can release all phones
  (Settings > SYSTEM > Hardware keys as shutter)
- **MONO** mode for a single phone
- **Remote trigger** (experimental, full version only): presses the shutter of Google Camera, Blackmagic
  Camera or other camera apps on all phones at the same moment

## Phones

Tested with **Google Pixel 7a** (recommended), **Pixel 10 Pro**, **Pixel 4** and **Xreal Beam Pro** (left or right
lens). Two phones of the same model give the best stereo pairs. Different models are synchronised as well (tested:
Pixel 4 with Xreal Beam Pro), but their lenses differ and the brightness of the two pictures can differ
considerably. SyncCamPhone needs **Android 10** or newer. Other phones may work if their camera allows manual frame
timing - **Probe (camera tests) -> Timing test** in the app tells you.

## Download and install

1. Download `SyncCamPhone_V0_109.apk` from the [Releases](../../releases) page on each phone.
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

Read the **[User Manual (PDF)](docs/SyncCamPhone_User_Manual_V0_109.pdf)** before the first use. Also in
[German](docs/SyncCamPhone_User_Manual_V0_109_DE.pdf), [French](docs/SyncCamPhone_User_Manual_V0_109_FR.pdf),
[Dutch](docs/SyncCamPhone_User_Manual_V0_109_NL.pdf), [Slovene](docs/SyncCamPhone_User_Manual_V0_109_SL.pdf),
[Chinese (Simplified)](docs/SyncCamPhone_User_Manual_V0_109_ZH.pdf) and
[Japanese](docs/SyncCamPhone_User_Manual_V0_109_JA.pdf) (the app itself is in English; the manuals keep its button and setting names in English).

## Quick start

1. Turn on the Wi-Fi hotspot on the CONTROL + CAMERA (or CONTROL only) phone and connect the camera
   phones to it.
2. Start the app on all phones: **CONTROL + CAMERA** on one, **CAMERA** on the other.
3. Choose the camera position (LEFT / RIGHT) and wait for the green **SYNC**.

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
- Every camera runs with manual exposure and a fixed frame duration; the frame phase is steered by briefly
  changing `SENSOR_FRAME_DURATION` (as in Google's libsoftwaresync / RecSync), so the frames of all phones
  start at the same time. A rate term trims each camera's own frame period, so cameras whose frames run
  slightly long or short (also other models) stay aligned.
- A photo uses the frame closest to the agreed moment on every phone; the time difference is reported after
  each photo.

## Authors

Damir Vrancic and Claude

## License

[MIT](LICENSE) - Copyright (c) 2026 Damir Vrancic
