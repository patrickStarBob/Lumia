#!/bin/bash
# Decode base64-stored launcher icons / logo (images only — native libraries
# are built from source by native/build-all.sh, never shipped prebuilt).
set -eu
cd "$(dirname "$0")/.."
find binary-assets -name '*.png.b64' | while read -r f; do
  out="${f#binary-assets/}"; out="${out%.b64}"
  mkdir -p "$(dirname "$out")"
  base64 -d "$f" > "$out"
  echo "decoded $out"
done
