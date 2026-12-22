#!/bin/sh
# Fetch pinned digidem nodejs-mobile Node 24 Android binaries (16 KB aligned),
# verify SHA-256, and stage libnode.so into jniLibs for CMake + APK packaging.
set -eu
VERSION="24.19.0-2"
URL="https://github.com/digidem/nodejs-mobile/releases/download/v${VERSION}/nodejs-mobile-android-${VERSION}.zip"
SHA256="f4a139514446fa33aabfe3b29b5ad589049345733273f55b8b603f747f05652c"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CACHE="$ROOT/.cache/nodejs-mobile"
mkdir -p "$CACHE"
ZIP="$CACHE/nodejs-mobile-android-${VERSION}.zip"
if [ ! -f "$ZIP" ]; then
  curl -fL --retry 3 -o "$ZIP" "$URL"
fi
echo "${SHA256}  $ZIP" | sha256sum -c -
rm -rf "$CACHE/extracted"
mkdir -p "$CACHE/extracted"
unzip -q -o "$ZIP" -d "$CACHE/extracted"
for ABI in arm64-v8a armeabi-v7a; do
  mkdir -p "$ROOT/android/app/src/main/jniLibs/$ABI"
  cp "$CACHE/extracted/bin/$ABI/libnode.so" "$ROOT/android/app/src/main/jniLibs/$ABI/libnode.so"
  echo "staged libnode.so ($ABI)"
done
