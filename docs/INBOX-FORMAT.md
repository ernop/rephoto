# Rephoto Inbox & Note Formats

This document describes the file formats exchanged with the Android app over `adb` and stored under `Documents/Rephoto/` on shared storage.

## 1. Inbox Files (`/sdcard/Android/data/local.rephoto/files/inbox/`)

The app polls its `inbox/` directory while in the foreground and atomically imports completed files (ignoring `.part` temporary files).

### `photos.json`

Required fields for external library browsing:

```json
{
  "made": "2026-10-23T18:30:00-07:00",
  "tiles": "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
  "b2_user_agent": "Mozilla/5.0 ...",
  "without_b2": 0,
  "subjects": [["outdoors", "Outdoors"], ["unread", "Not read yet"]],
  "photos": [
    {
      "sha256": "<64-hex-chars>",
      "b2_file_id": "<object-file-id>",
      "lat": 37.7749,
      "lng": -122.4194,
      "radius": 15,
      "by": "fix",
      "fix_age": 0,
      "taken": "2019-04-12T17:40:12-07:00",
      "bearing": 248.3,
      "fov": 71.5,
      "width": 4032,
      "height": 3024,
      "camera": "Phone Camera",
      "size": 3912345,
      "subject": "outdoors",
      "stays": true
    }
  ],
  "marks": {
    "<sha256>": {
      "favorite": true,
      "favorite_at": 1793062800000,
      "skipped": false,
      "skipped_at": null
    }
  },
  "not_matches": [["<old-sha256>", "IMG_20261023_192903274.jpg"]]
}
```

Optional per-photo fields:
- `source`: `"mine"` (default), `"historic"`, or `"base"`.
- `recorded`: `[lat, lng]` original EXIF coordinate when placed elsewhere.
- `path`: `[[lat, lng], [lat, lng]]` bounding fixes when `by == "between"`.

### `key.json` (Optional — for Backblaze B2 downloads)

```json
{
  "key_id": "<b2-readFiles-key-id>",
  "application_key": "<b2-application-key>"
}
```

### `depth.bin` (Optional — offline standpoint depth grids)

Little-endian binary payload encoding precomputed per-photo distance maps for the "Move" standpoint alignment guide (see `Depth.kt` and `DepthTest.kt` for exact header and `float16` payload layout).

## 2. Marks Sync (`/sdcard/Android/data/local.rephoto/files/marks.json`)

Written atomically by the app alongside a backup at `Documents/Rephoto/marks/marks.json`. Maps each photo `sha256` to `{ "favorite": bool, "favorite_at": epoch_ms|null, "skipped": bool, "skipped_at": epoch_ms|null }`.

## 3. Phone Notes (`Documents/Rephoto/`)

- **Retake notes (`Documents/Rephoto/<timestamp>.json`):** records `retake` filename, `sha256`, `old` (target photo SHA-256), `taken` (ISO-8601 with UTC offset), optional camera/pose telemetry (`zoom`, `heading`, `focal35`, `pitch`, `roll`, `lat`, `lng`, `accuracy`, `altitude`), and optional `stand` offset.
- **New spot notes (`Documents/Rephoto/base/<timestamp>.json`):** records `photo` filename, `sha256`, `taken`, coordinates, orientation, zoom, and focal length.
- **Here notes (`Documents/Rephoto/here/<id>.json`):** records manual on-location placement overrides (`sha256`, `lat`, `lng`, `accuracy`, `at`).
