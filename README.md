# F9 — Camera on 9 keys

A camera for Android phones with a keypad and no touchscreen.

[![Build](https://github.com/NineTailsFlip/f9/actions/workflows/build.yml/badge.svg)](https://github.com/NineTailsFlip/f9/actions/workflows/build.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/license-GPL--3.0--or--later-blue)](LICENSE)

F9 uses the look and the keys of the [Nine suite](https://git.sr.ht/~timofurrer/nine): black, a
numbered `*` menu and a hint bar. It is part of [NineTailsFlip](https://github.com/NineTailsFlip),
next to [G9](https://github.com/NineTailsFlip/g9), the gallery its photos open in.

## Features

- The picture fills the screen at the photo's shape (4:3); the photo is the sensor's full size
  (8 MP on the back camera of the ALT AT-M140).
- Made for shooting by hand, with nothing to set: OK, the camera key or a volume key shoots, and
  F9 does the rest.
  - It waits for the first calm moment after the key (pressing a key shakes a keypad phone), up
    to about a second, watching the accelerometer.
  - It keeps each frame short enough for the shake it measured: 1/40 to 1/15 s in the hand, up
    to 1/4 s with the phone lying on something. In dim light the ISO goes up instead.
  - It takes a burst of 3 to 6 frames with focus, colour and exposure held still. In good light
    it keeps the sharpest; in dim light it aligns the frames to the sharpest one and averages
    them, which takes the noise of the higher ISO back out. Things that moved between frames
    stay as the sharpest frame has them, so nothing comes out doubled.
  - A face in the picture sets the focus and the exposure.
  - Exposures are whole periods of the mains, so lamps don't band.
- Zoom, lighter/darker, focus on the middle, flash (off, auto, on), self-timer (3 s, 10 s), back
  and front camera, a rule-of-thirds grid.
- Photos go to DCIM/Camera, where G9 and every app find them; they come out upright however the
  phone was held.
- Other apps can ask for one photo (to attach it): F9 shows it after the shot, OK hands it over,
  Back takes another.
- Opens over the lock screen from the camera key; there it leaves the gallery and Settings out.
- Updates from GitHub Releases through the phone's Settings → Updates.

## Usage

| Key | Does |
|---|---|
| OK, Camera, Volume | Take a photo |
| Up / Down | Zoom in / out |
| Left / Right | Darker / lighter (½ EV steps) |
| `5` | Focus on the middle |
| `1` | Flash: off, auto, on |
| `2` | Self-timer: off, 3 s, 10 s |
| `3` | Back or front camera |
| `#` | Grid |
| `0` | The last photo, in the gallery |
| `*` | Menu; hold for Settings |
| Back | Cancel the timer; without one, close |

Settings: shutter sound, JPEG quality, grid.

## How it works

Camera2 directly, not CameraX: the bursts need per-frame control of the sensor.

- `CameraActivity` is the screen and the keys.
- `ShakeMeter` (in `Steady.kt`) reads the accelerometer, since the thor2 has no gyroscope. It
  low-passes gravity out, and what is left is the hand. `SteadyRules` decides when to fire and
  how long a frame may be.
- `Shooter` runs the camera on its own thread: the preview on a `TextureView`, full-size frames
  in a YUV `ImageReader`, and the burst with manual exposure. The exposure is the preview's
  auto-exposure, rebalanced by `ShotPlan`.
- `Stack` turns the burst into one picture:
  - it scores the sharpness of each frame and leaves out the ones the hand blurred;
  - it aligns the frames coarse to fine (1/32, 1/16 and 1/4 size, then tiles at full size to
    a fraction of a pixel), then fits one plane of motion through the tiles;
  - it averages the frames block by block, weighting each block by how well it agrees with the
    reference.
- `Develop` turns YUV into NV21, writes the JPEG and adds the EXIF itself (orientation,
  exposure, ISO, and how many frames were stacked, in Software).
- `PhotoStore` writes to MediaStore.

The arithmetic is free of Android and covered by unit tests on the JVM: shake, plans, alignment
on shifted noisy frames, noise reduction, and ghosts. On the phone a dim-room photo takes about
1.5 s after the burst: aligning ~0.45 s, merging ~0.75 s, the JPEG ~0.25 s.

The MediaTek HAL lists its own multi-frame noise reduction and anti-shake as unavailable on this
sensor (`mfbmodes` and `aismodes` are `[0]`), so F9 does both itself.

A camera that can shoot bursts lists its sizes slower than 20 frames a second as "high
resolution"; F9 takes its photo size from both lists, or it would miss the full sensor.

## Building

Requirements: JDK 17+, Android SDK (platform 34, build-tools 34).

```bash
git clone --recursive https://github.com/NineTailsFlip/f9.git
cd f9
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew :app:assembleDebug
```

Tests: `./gradlew :app:testDebugUnitTest`.

## License

GPL-3.0-or-later. `nine-core/` is a git submodule ([nine-core](https://github.com/NineTailsFlip/nine-core)).
