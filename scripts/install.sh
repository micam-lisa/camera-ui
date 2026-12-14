#!/usr/bin/env bash
# Build (composite: camera-core + eis-engine + device-lisa-config) and install.
set -euo pipefail
cd "$(dirname "$0")/.."
# CI-first project: use the wrapper if present, else a locally installed gradle.
if [ -x ./gradlew ]; then GRADLE=./gradlew; else GRADLE=gradle; fi
"$GRADLE" :app:assembleDebug
APK=$(ls -t app/build/outputs/apk/debug/*.apk | head -1)
echo "Installing $APK"
adb install -r "$APK"
adb shell am start -n org.micam.lisa.camera/.MainActivity
echo "Capture EIS evidence with: scripts/capture-logcat.sh"
