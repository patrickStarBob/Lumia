#!/bin/bash
# Build Lumia with a Gradle 8.13+ on PATH (or $GRADLE), JDK 17.
set -e
cd "$(dirname "$0")"
exec "${GRADLE:-gradle}" --no-daemon --console=plain "$@"
