#!/bin/sh
# WA Bridge Gradle bootstrap wrapper.
# Downloads the pinned Gradle 8.9 distribution (SHA-256 verified) into
# ~/.gradle/wrapper/dists on first use, then delegates to it. This keeps the
# wrapper fully text-committable; `gradle wrapper` can regenerate the
# standard binary wrapper jar locally if preferred.
set -eu
GRADLE_VERSION="8.9"
GRADLE_SHA256="d725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab"
DIST_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}/wrapper/dists/gradle-${GRADLE_VERSION}-bin/wa-bridge"
GRADLE_BIN="$DIST_HOME/gradle-${GRADLE_VERSION}/bin/gradle"
if [ ! -x "$GRADLE_BIN" ]; then
  mkdir -p "$DIST_HOME"
  TMP_ZIP="$DIST_HOME/gradle-${GRADLE_VERSION}-bin.zip.tmp"
  echo "Downloading Gradle ${GRADLE_VERSION}..." >&2
  curl -fL --retry 3 -o "$TMP_ZIP" "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"
  echo "${GRADLE_SHA256}  $TMP_ZIP" | sha256sum -c - >/dev/null
  mv "$TMP_ZIP" "$DIST_HOME/gradle-${GRADLE_VERSION}-bin.zip"
  (cd "$DIST_HOME" && unzip -q -o "gradle-${GRADLE_VERSION}-bin.zip")
fi
exec "$GRADLE_BIN" "$@"
