# Rephoto

Computational rephotography toolkit for finding old photo viewpoints, lining up retakes live in the field, comparing pairs interactively, and computing geometric alignments.

## Components

- **`android/`** — Kotlin/Compose + CameraX + MapLibre + OpenCV Android app for browsing nearby old photos, capturing new spots locally, lining up retakes live with FFT orientation-correlation matching and standpoint hints, and post-capture homography alignment.
- **`local-viewer/`** — Pure Python 3.12 stdlib web server reading New spots, retake notes, and JPEGs directly from a USB-connected phone via `adb` for interactive split, side-by-side, blend, blink, edge-overlay, and lighting comparisons.
- **`web/`** — Zero-dependency ES modules and stylesheet (`gif-maker.js`, `rephoto-light.js`, `rephoto-edges.js`, `photo-zoom.js`, `rephoto-custom-math.js`, `rephoto-pair.js`, `rephoto-pairs.js`, `rephoto-not-a-match.js`, `rephoto-dom.js`, `rephoto.css`).
- **`python/rephoto_lib/`** — Python alignment, 3D standpoint geometry, and caption formatting modules (`rephoto_adjust.py`, `rephoto_standpoints.py`, `rephoto_words.py`).
- **`tools/rephoto_area_harvest.py`** — Bounding-box CLI for discovering outdoor archival candidates (Wikimedia Commons, Flickr, RoadsideArchitecture) and rendering labeled 4×4 contact sheets.
- **`copy-into.sh`** — Copies canonical Python/JS/CSS modules with SHA-256 verification manifests into consuming projects.

## Quick Start & Tests

### Android App (`android/`)

Requires JDK 21, Android SDK, and a PKCS12 keystore under `android/signing/` (excluded from git).

```bash
cd android
./new-signing-key.sh   # first time only on primary build machine
./build.sh             # runs JVM unit tests + builds signed release APK into out/
```

See [docs/INBOX-FORMAT.md](docs/INBOX-FORMAT.md) for the JSON/binary files used when pushing an external photo library to the phone over `adb`. Local "New spot" capture works entirely on-device without a photo catalog or cloud account.

### Local USB-ADB Viewer (`local-viewer/`)

Requires Python 3.12+ and Android `adb` platform-tools:

```bash
cd local-viewer
python3 -m unittest -v test_server
python3 -u server.py   # listens on http://127.0.0.1:8793/
```

### Shared Web Modules (`web/`)

```bash
node --test web/tests/*.mjs
```

### Python Modules & Harvester (`python/`, `tools/`)

```bash
python3 -m py_compile python/rephoto_lib/*.py tools/rephoto_area_harvest.py
```
