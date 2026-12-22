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
# libnode.so DT_NEEDED includes libc++_shared.so — without packaging it the
# bridge dies silently on load (UnsatisfiedLinkError). Stage it from the NDK.
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_DIR" ] && [ -n "${ANDROID_HOME:-}" ]; then
  NDK_DIR="$ANDROID_HOME/ndk/26.1.10909125"
fi
for ABI in arm64-v8a armeabi-v7a; do
  mkdir -p "$ROOT/android/app/src/main/jniLibs/$ABI"
  cp "$CACHE/extracted/bin/$ABI/libnode.so" "$ROOT/android/app/src/main/jniLibs/$ABI/libnode.so"
  case "$ABI" in
    arm64-v8a) TRIPLE="aarch64-linux-android" ;;
    *) TRIPLE="arm-linux-androideabi" ;;
  esac
  STL=""
  if [ -n "$NDK_DIR" ]; then
    for CAND in       "$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$TRIPLE/libc++_shared.so"       "$NDK_DIR/toolchains/llvm/prebuilt/darwin-x86_64/sysroot/usr/lib/$TRIPLE/libc++_shared.so"; do
      if [ -f "$CAND" ]; then STL="$CAND"; break; fi
    done
  fi
  if [ -z "$STL" ]; then
    echo "ERROR: libc++_shared.so not found for $ABI (NDK_DIR=$NDK_DIR)" >&2
    exit 1
  fi
  cp "$STL" "$ROOT/android/app/src/main/jniLibs/$ABI/libc++_shared.so"
  echo "staged libnode.so + libc++_shared.so ($ABI)"
done
