#!/usr/bin/env bash
# Copy canonical Rephoto modules into a consuming repository with SHA-256 verification files.
#
# Usage:
#   ./copy-into.sh --gif-only <js-dir>
#   ./copy-into.sh --python-dir <dir> --js-dir <dir> --css-dir <dir> --manifest <sha256-file> [--base-dir <repo-root>]
set -euo pipefail

HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"

PY_FILES=(
  rephoto_words.py
  rephoto_standpoints.py
  rephoto_adjust.py
)

JS_FILES=(
  gif-maker.js
  rephoto-dom.js
  rephoto-edges.js
  rephoto-light.js
  rephoto-custom-math.js
  photo-zoom.js
  rephoto-not-a-match.js
  rephoto-pair.js
  rephoto-pairs.js
)

CSS_FILES=(
  rephoto.css
)

usage() {
  echo "usage:" >&2
  echo "  $0 --gif-only <js-dir>" >&2
  echo "  $0 --python-dir <dir> --js-dir <dir> --css-dir <dir> --manifest <file> [--base-dir <root>]" >&2
  exit 2
}

gif_only_dir=""
python_dir=""
js_dir=""
css_dir=""
manifest=""
base_dir=""

while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --gif-only)
      [[ "$#" -ge 2 ]] || usage
      gif_only_dir="$2"
      shift 2
      ;;
    --python-dir)
      [[ "$#" -ge 2 ]] || usage
      python_dir="$2"
      shift 2
      ;;
    --js-dir)
      [[ "$#" -ge 2 ]] || usage
      js_dir="$2"
      shift 2
      ;;
    --css-dir)
      [[ "$#" -ge 2 ]] || usage
      css_dir="$2"
      shift 2
      ;;
    --manifest)
      [[ "$#" -ge 2 ]] || usage
      manifest="$2"
      shift 2
      ;;
    --base-dir)
      [[ "$#" -ge 2 ]] || usage
      base_dir="$2"
      shift 2
      ;;
    *)
      usage
      ;;
  esac
done

if [[ -n "$gif_only_dir" ]]; then
  [[ -z "$python_dir" && -z "$js_dir" && -z "$css_dir" && -z "$manifest" ]] || usage
  mkdir -p "$gif_only_dir"
  cp "${HERE}/web/gif-maker.js" "${gif_only_dir}/gif-maker.js"
  (
    cd "$gif_only_dir"
    sha256sum gif-maker.js > gif-maker.sha256
  )
  echo "Copied gif-maker.js + gif-maker.sha256 into $(cd "$gif_only_dir" && pwd)"
  exit 0
fi

[[ -n "$python_dir" && -n "$js_dir" && -n "$css_dir" && -n "$manifest" ]] || usage

mkdir -p "$python_dir" "$js_dir" "$css_dir" "$(dirname "$manifest")"

copied=()
for f in "${PY_FILES[@]}"; do
  cp "${HERE}/python/rephoto_lib/${f}" "${python_dir}/${f}"
  copied+=("${python_dir}/${f}")
done
for f in "${JS_FILES[@]}"; do
  cp "${HERE}/web/${f}" "${js_dir}/${f}"
  copied+=("${js_dir}/${f}")
done
for f in "${CSS_FILES[@]}"; do
  cp "${HERE}/web/${f}" "${css_dir}/${f}"
  copied+=("${css_dir}/${f}")
done

manifest_abs="$(cd "$(dirname "$manifest")" && pwd)/$(basename "$manifest")"
if [[ -z "$base_dir" ]]; then
  base_abs="$(dirname "$manifest_abs")"
else
  base_abs="$(cd "$base_dir" && pwd)"
fi

python3 - "$base_abs" "$manifest_abs" "${copied[@]}" <<'PY'
import hashlib
import os
import sys
from pathlib import Path

base = Path(sys.argv[1]).resolve()
manifest = Path(sys.argv[2]).resolve()
entries = []
for raw in sys.argv[3:]:
    p = Path(raw).resolve()
    digest = hashlib.sha256(p.read_bytes()).hexdigest()
    rel = os.path.relpath(p, base).replace(os.sep, "/")
    entries.append((rel, digest))
entries.sort()
manifest.write_text("".join(f"{digest}  {rel}\n" for rel, digest in entries), encoding="utf-8")
PY

echo "Copied ${#copied[@]} Rephoto files and wrote manifest ${manifest_abs}"
