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
- OK, the camera key or a volume key shoots at once: continuous autofocus and exposure are
  already settled, so F9 doesn't meter again (it does with the flash).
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

Camera2 directly, not CameraX: the burst modes to come need per-frame control of the sensor.
`Shooter` runs the camera on its own thread (preview on a `TextureView`, a JPEG `ImageReader`),
`CameraActivity` is the screen and the keys, `PhotoStore` writes to MediaStore, and `CameraMath`
holds the arithmetic (sizes, zoom crop, orientation), covered by unit tests.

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
