#!/bin/bash
# Decode base64-stored binary assets (native libs, launcher icons, logo).
# Stored under binary-assets/<original path>.b64 (large files split as .b64.000, .001, ...)
# so the repository stays text-only.
set -e
cd "$(dirname "$0")/.."
find binary-assets -name '*.b64' | while read -r f; do
  out="${f#binary-assets/}"; out="${out%.b64}"
  mkdir -p "$(dirname "$out")"
  base64 -d "$f" > "$out"
  echo "decoded $out"
done
find binary-assets -name '*.b64.000' | while read -r f; do
  base="${f%.000}"
  out="${base#binary-assets/}"; out="${out%.b64}"
  mkdir -p "$(dirname "$out")"
  cat "$base".[0-9][0-9][0-9] | base64 -d > "$out"
  echo "decoded $out"
done
