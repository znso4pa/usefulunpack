#!/bin/bash
set -euo pipefail
# Build the reference local plugin and package it for Settings -> Local plugins.
# Requires ANDROID_NDK_HOME and cargo-ndk (same prerequisites as build.sh).
PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
  export ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME/ndk/"*/ | sort -r | head -1)
fi
OUT="$PROJECT_DIR/dist/plugin-sample"
rm -rf "$OUT"
mkdir -p "$OUT/lib/arm64-v8a" "$OUT/lib/armeabi-v7a"
cd "$PROJECT_DIR"
for pair in "aarch64-linux-android:arm64-v8a" "armv7-linux-androideabi:armeabi-v7a"; do
  target="${pair%%:*}"
  abi="${pair##*:}"
  cargo ndk --target "$target" --platform 26 build --release -p archive_plugin-sample
  cp -f "target/$target/release/libarchive_plugin_sample.so" "$OUT/lib/$abi/"
done
ARM64_SHA=$(shasum -a 256 "$OUT/lib/arm64-v8a/libarchive_plugin_sample.so" | awk '{print $1}')
ARMV7_SHA=$(shasum -a 256 "$OUT/lib/armeabi-v7a/libarchive_plugin_sample.so" | awk '{print $1}')
cat > "$OUT/plugin.json" <<JSON
{
  "id": "sample-uupk",
  "name": "Sample UUPK",
  "version": "1.0",
  "abi": 2,
  "extensions": ["uupk"],
  "sha256": {
    "arm64-v8a": "$ARM64_SHA",
    "armeabi-v7a": "$ARMV7_SHA"
  },
  "library": {
    "arm64-v8a": "lib/arm64-v8a/libarchive_plugin_sample.so",
    "armeabi-v7a": "lib/armeabi-v7a/libarchive_plugin_sample.so"
  }
}
JSON
cd "$OUT"
rm -f "$PROJECT_DIR/dist/sample-uupk.zip"
zip -qr "$PROJECT_DIR/dist/sample-uupk.zip" .
echo "Plugin package: $PROJECT_DIR/dist/sample-uupk.zip"
