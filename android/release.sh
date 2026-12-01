#!/usr/bin/env bash
# Builds the signed release bundle for Google Play:
#   app/build/outputs/bundle/release/app-release.aab
# The upload key lives outside this (public) repo, in ~/Documents/ASCII CAM Upload Key/.
set -euo pipefail
cd "$(dirname "$0")"
KEYDIR="${ASCIICAM_KEY_DIR:-$HOME/Documents/ASCII CAM Upload Key}"
PW_FILE="$KEYDIR/PASSWORDS.txt"
[ -f "$PW_FILE" ] || { echo "No upload key found in $KEYDIR" >&2; exit 1; }
export JAVA_HOME="${JAVA_HOME:-$HOME/.jdks/jdk-17.0.20.1+1}"
export ASCIICAM_KEYSTORE_FILE="$KEYDIR/ascii-cam-upload.jks"
export ASCIICAM_KEY_ALIAS=upload
export ASCIICAM_KEYSTORE_PASSWORD="$(sed -n 's/^Store password: //p' "$PW_FILE")"
export ASCIICAM_KEY_PASSWORD="$(sed -n 's/^Key password: *//p' "$PW_FILE")"
./gradlew --no-daemon "${@:-bundleRelease}"
