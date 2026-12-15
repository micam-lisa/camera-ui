#!/usr/bin/env bash
# EIS/HAL evidence bundle from a connected `lisa` (run after toggling EIS
# and recording a few seconds of video with each path).
set -euo pipefail
OUT="${1:-$HOME/micam-lisa-eis-evidence-$(date +%Y%m%d_%H%M%S)}"
mkdir -p "$OUT"
adb shell dumpsys media.camera > "$OUT/dumpsys-media.camera.txt" 2>&1 || true
adb logcat -d -s EisEngine:V CameraCore:V CaptureProbe:V MiCamLisa:V AdbControl:V VerboseLog:V FaceTrace:V PostProcess:V TimelapseMuxer:V BarcodeAnalyzer:V FaceAnalyzer:V GestureAnalyzer:V Camera2Test:V > "$OUT/logcat-eis.txt" 2>&1 || true
adb shell dumpsys sensorservice > "$OUT/sensors.txt" 2>&1 || true
echo "Wrote $OUT/"
echo "Attach dumpsys-media.camera.txt + logcat-eis.txt to the verification PR."
