#!/usr/bin/env bash
# Keeps a test device awake for the duration of a session.
#
# A phone with a 10-minute screen timeout disconnects from adb, drops the
# tunnel under test and invalidates long measurements. This script turns on
# "stay awake while charging", raises the screen-off timeout and, as a belt
# and braces, touches the screen every few minutes from the shell loop.
#
# Usage: scripts/keep-awake.sh [serial] [interval-seconds]
#   serial   adb serial (default: $ANDROID_SERIAL, otherwise the only device)
#   interval how often to nudge the screen (default 240 s)
set -euo pipefail

adb=${ADB:-$HOME/android-sdk/platform-tools/adb}
serial=${1:-${ANDROID_SERIAL:-}}
[ -n "$serial" ] && adb="$adb -s $serial"
interval=${2:-240}

# `stayon` is the persistent switch VpnService-style tests need: it survives
# the screen-off timer and works on unrooted devices.
$adb shell svc power stayon true >/dev/null
$adb shell settings put system screen_off_timeout 2147483647 >/dev/null 2>&1 || true
$adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
$adb shell wm dismiss-keyguard >/dev/null 2>&1 || true

echo "keep-awake: $($adb shell getprop ro.product.model | tr -d '\r') stayon=true interval=${interval}s"
while true; do
  sleep "$interval"
  if ! $adb get-state >/dev/null 2>&1; then
    echo "keep-awake: device gone" >&2
    exit 1
  fi
  # A no-op tap keeps the screen alive without changing UI state.
  $adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
done
