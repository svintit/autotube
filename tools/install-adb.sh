#!/usr/bin/env bash
# Build the fork and install it over the existing fork on the phone, keeping app data
# (settings, permissions, Google sign-in cookies, bookmarks): same package, same signing key.
# Usage: tools/install-adb.sh [adb-serial]
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/Users/traian/android-build/jdk-17/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/Users/traian/android-build/sdk}"
./gradlew assembleRelease --console=plain
APK="$HOME/.autotube-build/app/outputs/apk/release/app-release.apk"
DEV="${1:-}"
if [ -z "$DEV" ]; then
  DEV="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
fi
if [ -z "$DEV" ]; then echo "No adb device connected" >&2; exit 1; fi
adb -s "$DEV" install -r -i com.android.vending "$APK"
echo "Installed over the existing fork (data kept)."
echo "If Android Auto no longer lists AutoTube, open AutoTube on the phone and tap 'Set up on this phone' once."
