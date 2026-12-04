#!/usr/bin/env bash
# Runs EmpathyChatDeviceTest#recoversFromANetworkDrop on $ANDROID_SERIAL against a local Empathy
# API server on the host (port 8002), cutting the device's network mid-test.
# Usage: ANDROID_SERIAL=emulator-5560 scripts/empathy-network-drop.sh <seekerToken> <listenerToken> <listenerId> [offSeconds]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
: "${ANDROID_SERIAL:?set ANDROID_SERIAL}"
if [[ $# -lt 3 ]]; then
  echo "usage: ANDROID_SERIAL=<emulator> $0 <seekerToken> <listenerToken> <listenerId> [offSeconds]" >&2
  exit 2
fi
OFF="${4:-15}"
net() { adb shell svc wifi "$1" >/dev/null 2>&1 || true; adb shell svc data "$1" >/dev/null 2>&1 || true; }
WATCHER=
cleanup() {
  [[ -n "$WATCHER" ]] && kill "$WATCHER" 2>/dev/null || true
  net enable
}
trap cleanup EXIT
net enable
# Cleared before the watcher starts, so it cannot see a previous run's marker.
adb logcat -c
(
  # Wait until the test has connected and joined, then drop and restore the network. The log is
  # read into a variable: `adb logcat | grep -q` under pipefail fails when grep exits first. The
  # budget (20 minutes) covers a cold build and install; a failed build stops the watcher.
  for _ in $(seq 1 2400); do
    log="$(adb logcat -d -s EmpathyChatDeviceTest 2>/dev/null || true)"
    if [[ "$log" == *"chat:join_session acked"* ]]; then
      echo "network off for ${OFF}s"; net disable; sleep "$OFF"; net enable; echo "network on"
      exit 0
    fi
    sleep 0.5
  done
  echo "the test never joined the room; the network was left on" >&2
) &
WATCHER=$!
status=0
"$ROOT/gradlew" -p "$ROOT" -q :socketio-android:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.kaeferfreund.socketio.android.EmpathyChatDeviceTest#recoversFromANetworkDrop \
  -Pandroid.testInstrumentationRunnerArguments.networkDrop=true \
  -Pandroid.testInstrumentationRunnerArguments.empathyServer=http://10.0.2.2:8002 \
  -Pandroid.testInstrumentationRunnerArguments.seekerToken="$1" \
  -Pandroid.testInstrumentationRunnerArguments.listenerToken="$2" \
  -Pandroid.testInstrumentationRunnerArguments.listenerId="$3" || status=$?
if [[ "$status" -ne 0 ]]; then kill "$WATCHER" 2>/dev/null || true; fi
wait "$WATCHER" 2>/dev/null || true
WATCHER=
adb logcat -d -s EmpathyChatDeviceTest || true
exit "$status"
