#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BUILD_DIR="$ROOT/build"
mkdir -p "$BUILD_DIR"

PLATFORM_JAR="$(ls -d "$SDK"/platforms/android-* | sort -V | tail -n 1)/android.jar"
D8_BIN="$(ls -d "$SDK"/build-tools/* | sort -V | tail -n 1)/d8"

rm -f "$BUILD_DIR"/*.class "$BUILD_DIR"/lea_enabler.jar
javac --release 17 -cp "$PLATFORM_JAR" -d "$BUILD_DIR" "$ROOT/src/LeaEnabler.java"
"$D8_BIN" --min-api 31 --output "$BUILD_DIR/lea_enabler.jar" "$BUILD_DIR"/*.class

echo "Built: $BUILD_DIR/lea_enabler.jar"

if [[ "${1:-}" != "--no-push" ]]; then
  adb shell "rm -f /data/local/tmp/lea_enabler.jar"
  adb push "$BUILD_DIR/lea_enabler.jar" /data/local/tmp/lea_enabler.jar
  adb shell "chmod 444 /data/local/tmp/lea_enabler.jar"
  echo "Pushed to /data/local/tmp/lea_enabler.jar"
fi
