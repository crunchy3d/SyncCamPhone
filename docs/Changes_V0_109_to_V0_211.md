# SyncCamPhone: changes from V0.109 to V0.211

V0.211 is the first published version after V0.109. It includes everything from the unpublished
versions V0.110 / V0.201 to V0.210.

## Photo formats (PHOTO settings)

- New format choice **JPEG / HDR+ / Astro**, plus **Save DNG** (off / on) for HDR+ and Astro.
  The old formats RAW, RAW+JPEG, HDR (bracketing) and Night, and the separate HDR & ASTRO tab, are
  gone. The Astro settings are now under Format.
- **JPEG**: own exposure limits, **Slowest shutter** (1/125 to 1/4 s) and **Max ISO** (default 400).
- **HDR+** (new): a burst of 3 to 15 frames of the same exposure, taken around the press, aligned and
  merged on the phone. Less noise and more dynamic range than a single photo, in daylight and at
  night. **Max frames** sets the upper limit.
  - **Long frames:** in dark scenes HDR+ adds a block of longer frames after the short ones (up to
    about 1/4 s handheld, up to 1 s on a tripod; the phone detects a tripod by itself with the
    gyroscope). The short frames keep bright lights from burning out, the long frames bring out
    the shadows.
  - **Long-frame test** (SYSTEM): every phone measures its own long-frame timing once (again after
    a system update). Without a passed test a phone takes HDR+ without long frames. The values are
    measured, not typed. The Xreal Beam Pro cannot keep long frames in step and shows a clear note.
  - **OIS factor** (SYSTEM): how much the lens stabiliser helps handheld long frames (default 30).
  - **Moving people and objects** are taken whole from one frame (no doubled faces or hands).
  - Low-contrast scenes (fog, a white sheet of paper) get a normal middle brightness instead of
    turning washed out.
- **Astro**:
  - The long frames of both phones now start together within about 1 ms (before: several ms).
  - A bright preview for framing and focusing while Astro waits.
  - **Light colour** White / Soft (default) / Full: the colour of lamps and street lights.
  - Sharpening also in Astro, adaptive, with no dark rings around stars and lights.
- **Self-timer** (seconds before the shot, beeps 3-2-1; in a time-lapse only before the first shot).
- **Time-lapse AE**: new option **keep shutter** (the shutter speed stays, ISO follows the light).
  Time-lapse and the shutter now wait until all phones have saved the previous photo (all formats).

## Image quality

- Night photos: much less noise (noise-aware brightening per area, denoising of fine and coarse
  colour noise), without halos around windows and edges.
- More fine detail (lens sharpening) without white halos.
- Telephoto and ultra-wide lenses in HDR+, Astro and DNG now use their own sensor's RAW image:
  real 5x detail on the Pixel 10 Pro telephoto, real ultra-wide view on the Pixel 7a and 10 Pro.
  The ultra-wide distortion is corrected like in the camera's own JPEG.
- **DNG files**:
  - Lossless compression (SYSTEM > DNG compression, default lossless): about half the size,
    same data.
  - The phone's colour matrix and white balance are stored in every DNG, so RAW editors
    (RawTherapee, Lightroom, ...) show colours close to the app's JPEG.
- Faster exposure (AE) after a big change of light (dark to daylight about 6 s instead of 14 s).

## Speed

- The merge and the developing of HDR+ photos run on the phone's graphics processor (GPU) on all
  tested phones, including the Xreal Beam Pro, so a photo is ready noticeably sooner.
- The CAMERA phone develops its photo at the same time as the CONTROL instead of after it.

## Synchronisation

- **Faster sync after a restart**: each phone remembers the clock drift per CONTROL phone, so the
  pair is in step within a few seconds.
- **Shot waits for sync**: if a CAMERA phone is not within 1 ms (for example right after the frame
  rate changed), the shot waits up to 8 s; if sync does not come, no photo is taken (instead of a
  photo pair that is not simultaneous).
- **Hotspot on a CAMERA phone** now works (before, only a hotspot on the CONTROL phone synchronised).
- The **Wi-Fi asym** value (SYSTEM > Sync) is kept after closing the app and written into every
  info file.

## New tools

- **Leveller**: a horizon line on the live picture with level and pitch, green when level; offsets
  per phone (typed or taken from the sensor); the CONTROL shows the level and pitch difference
  between the left and right phone.
- **Night preview gain**: the live picture is brightened at night (up to 64x, only on the screen),
  so you can frame and focus.
- **Reset & backup** (SYSTEM): save and load settings and calibrations as files
  (Download/SyncCamPhone/Backup), reset settings (optionally also on the camera phones) and reset
  calibrations (clock, offsets, leveller offsets, Long-frame test, ...).
- **Sound offset per phone** (VIDEO), kept after restarts.
- **Front lens** offered / hidden (SYSTEM > Lens).
- New diagnostics on the Probe screen (for other phone models): **Physical RAW test** and
  **Astro start-timing test**; the results can be sent with Share.
- Info files now also note the battery level, temperature and screen brightness at each shot.
- **JPEG learning** (SYSTEM, experimental, default off): for phones whose JPEGs come out too dark
  after AE (seen on the Pixel 8 Pro main lens).

## Fixes and smaller changes

- New default photo aspect ratio **16:9** (was 4:3); saved settings are kept.
- New time-lapse defaults: interval **5 s**, **300** frames (10 s of video at 30 fps).
- Remote trigger works with the new Google Camera shutter button.
- Pixel 7a ultra-wide: the right sensor is used for each format (video / JPEG / RAW).
- Settings in portrait: fields that did not fit side by side are stacked.
- The on-screen keyboard no longer covers the field being edited.
- Many timing fixes for HDR+ and Astro on the Pixel 7a, Pixel 4 and Pixel 10 Pro.

Authors: Damir Vrancic and Claude
