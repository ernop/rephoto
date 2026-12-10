# rephoto — Agent Entry Point

Canonical repository for the Rephoto Android app (`android/`), USB-ADB local viewer (`local-viewer/`), shared browser comparison/GIF ES modules (`web/`), standalone Python alignment/standpoint/wording helpers (`python/rephoto_lib/`), and historic area harvester (`tools/`).

## Commands

```bash
# Android unit tests + release APK build (uses gitignored android/signing/)
cd android && ./build.sh

# Local USB-ADB viewer unit tests
cd local-viewer && python3 -m unittest -v test_server

# Shared JS module unit tests
node --test web/tests/*.mjs

# Python syntax check
python3 -m py_compile python/rephoto_lib/*.py tools/rephoto_area_harvest.py
```

## Rules

- **Secrets and keystores stay out of git:** `android/signing/` (`rephoto.p12`, `password.txt`, optional `expected-cert.sha256`), `android/out/`, and `local-viewer/data/` are gitignored. Never commit signing keys or create a second signing key when an app is already installed on a device.
- **Keep `web/` and `python/rephoto_lib/` self-contained:** Zero framework/ORM imports in `python/rephoto_lib/` (`rephoto_words.py` uses stdlib only; `rephoto_adjust.py` and `rephoto_standpoints.py` use `numpy`/`scipy`/`cv2`/`PIL` only) and zero external runtime dependencies in `web/`. Consuming repos copy these files via `./copy-into.sh` and verify SHA-256 checksums.
- **Docs:** Update [README.md](README.md) and [docs/INBOX-FORMAT.md](docs/INBOX-FORMAT.md) whenever file schemas, CLI flags, or build steps change.
