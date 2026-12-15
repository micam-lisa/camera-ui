#!/usr/bin/env bash
# adb command surface for MiCam Lisa — no touch input needed.
# Usage: scripts/adb-control.sh <capture|video|mode <MODE>|eis on|off|torch on|off|filter|doc|status|logs>
# Works whether or not the app is running (activity extras via shell start,
# broadcast when running). See AdbControl.kt for the full command set.
set -euo pipefail
PKG="org.micam.lisa.camera"
ACT="$PKG/.MainActivity"

start_with() { adb shell am start -n "$ACT" "$@"; }
broadcast() { adb shell am broadcast -a "$PKG.$1" "${@:2}"; }

case "${1:-status}" in
  capture) start_with --es cmd capture ;;
  video|record) start_with --es cmd video ;;
  mode) shift; start_with --es cmd mode --es mode "$1" ;;
  eis) shift; case "${1:-}" in on) start_with --es cmd eis --ez on true ;; off) start_with --es cmd eis --ez on false ;; *) echo "usage: eis on|off" >&2; exit 2;; esac ;;
  torch) shift; case "${1:-}" in on) start_with --es cmd torch --ez on true ;; off) start_with --es cmd torch --ez on false ;; *) echo "usage: torch on|off" >&2; exit 2;; esac ;;
  filter) start_with --es cmd filter ;;
  toggle) shift; case "${2:-}" in on) start_with --es cmd "$1" --ez on true ;; off) start_with --es cmd "$1" --ez on false ;; flip|"") start_with --es cmd "$1" ;; *) echo "usage: toggle <name> on|off" >&2; exit 2;; esac ;;
  doc) start_with --es cmd doc ;;
  status) start_with --es cmd status; adb logcat -d -s AdbControl:V | tail -n 5 ;;
  quit) start_with --es cmd quit ;;
  logs) adb logcat -s AdbControl:V CameraCore:V EisEngine:V Camera2Test:V MiCamLisa:V VerboseLog:V FaceTrace:V PostProcess:V TimelapseMuxer:V BarcodeAnalyzer:V FaceAnalyzer:V GestureAnalyzer:V CaptureProbe:V ;;
  bcapture) broadcast CAPTURE ;;
  bvideo) broadcast VIDEO ;;
  bmode) shift; broadcast MODE --es mode "$1" ;;
  bstatus) broadcast STATUS; sleep 1; adb logcat -d -s AdbControl:V | tail -n 5 ;;
  *) echo "usage: $0 <capture|video|mode MODE|eis on|off|torch on|off|filter|doc|status|quit|logs|bcapture|bvideo|bmode MODE|bstatus>" >&2; exit 2 ;;
esac
