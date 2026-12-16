#!/usr/bin/env bash
# Builds the Go library from tsbridge/ with gomobile:
#   app/libs/tsbridge.aar      arm64, used by release builds (phones)
#   app/libs/tsbridge-dev.aar  arm64 + x86_64, used by debug builds (emulator)
#
# Usage: tools/build-aar.sh [release|dev|all]   (default: all)
#
# The module is copied to a fixed temporary directory and built there.
# gomobile records the module's directory in the library's build info, and
# -trimpath does not remove it, so building from a fixed path keeps the output
# independent of where the repository is checked out.
set -euo pipefail

here="$(cd "$(dirname "$0")/.." && pwd)"
work="${WORK_DIR:-/tmp/kdec-aar-build}"

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME is not set (see docs/building.md)}"
command -v gomobile >/dev/null || { echo "gomobile not found on PATH (see docs/building.md)" >&2; exit 1; }

rm -rf "$work"; mkdir -p "$work"
cp -r "$here/tsbridge" "$work/tsbridge"
rm -f "$work/tsbridge"/*.aar "$work/tsbridge"/*-sources.jar

# -s -w                  strip Go symbol tables (about half the size)
# max-page-size=16384    16 KB ELF alignment, required on 16 KB page devices
#                        (Android 15+). Check with: readelf -lW libgojni.so
cd "$work/tsbridge"
mkdir -p "$here/app/libs"

bind() { # bind <targets> <output name>
  GOFLAGS=-trimpath gomobile bind -trimpath \
    -target="$1" -androidapi 26 \
    -ldflags "-s -w -extldflags=-Wl,-z,max-page-size=16384" \
    -o "$work/$2" .
  cp "$work/$2" "$here/app/libs/$2"
  echo "built app/libs/$2"
}

case "${1:-all}" in
  release) bind android/arm64 tsbridge.aar ;;
  dev)     bind android/arm64,android/amd64 tsbridge-dev.aar ;;
  all)     bind android/arm64 tsbridge.aar
           bind android/arm64,android/amd64 tsbridge-dev.aar ;;
  *)       echo "usage: $0 [release|dev|all]" >&2; exit 2 ;;
esac
rm -rf "$work"
