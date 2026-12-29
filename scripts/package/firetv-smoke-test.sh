#!/usr/bin/env bash
# Installs the Fire TV app's signed APK on an emulator of Android TV 7.1, the
# oldest system the app supports, starts it from the TV's launcher and waits
# for its first screen. It can't show how the app plays on a Fire TV: the
# emulator has neither its decoders nor its remote.
#
# Usage: scripts/package/firetv-smoke-test.sh <signed.apk>
# Environment: ANDROID_HOME. Needs /dev/kvm. SCREENSHOT names a PNG to write.
set -euo pipefail

image="system-images;android-25;android-tv;x86"
package=dev.vibecook.flux
die() { echo "firetv-smoke-test.sh: $*" >&2; exit 1; }
apk=${1:-}
[ -f "$apk" ] || die "usage: firetv-smoke-test.sh <signed.apk>"
[ -w /dev/kvm ] || die "/dev/kvm is missing, or this user can't write to it"

tmp=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/flux-tv.XXXXXX")
export ANDROID_AVD_HOME="$tmp" ANDROID_SERIAL=emulator-5554
adb="${ANDROID_HOME:?}/platform-tools/adb"
bin="$ANDROID_HOME/cmdline-tools/latest/bin"
emulator=""
cleanup() {
  if [ -n "$emulator" ]; then kill "$emulator" 2> /dev/null || true; wait "$emulator" 2> /dev/null || true; fi
  rm -rf "$tmp"
}
trap cleanup EXIT

# until_true SECONDS WHAT COMMAND...: runs COMMAND until it succeeds.
until_true() {
  local end=$((SECONDS + $1)) what=$2
  shift 2
  until "$@" > /dev/null 2>&1; do
    if [ "$SECONDS" -ge "$end" ]; then
      tail -n 30 "$tmp/emulator.log" >&2
      timeout 20 "$adb" logcat -d -t 200 >&2 || true
      die "no $what in time"
    fi
    sleep 1
  done
}
booted() { [ "$(timeout 10 "$adb" shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; }
installed() { timeout 120 "$adb" install -r "$apk"; }
shows() {
  local screen
  timeout 30 "$adb" shell uiautomator dump /data/local/tmp/screen.xml
  screen=$(timeout 10 "$adb" shell cat /data/local/tmp/screen.xml)
  grep -q "$1" <<< "$screen"
}

(yes || true) | "$bin/sdkmanager" --install emulator platform-tools "$image" > "$tmp/sdk.log" 2>&1 \
  || { tail -n 20 "$tmp/sdk.log" >&2; die "sdkmanager couldn't install the emulator"; }
echo no | "$bin/avdmanager" create avd --name flux-tv --package "$image" --device tv_1080p > "$tmp/avd.log" 2>&1 \
  || { cat "$tmp/avd.log" >&2; die "avdmanager couldn't make the TV"; }
"$ANDROID_HOME/emulator/emulator" -avd flux-tv -port 5554 -no-window -no-audio -no-boot-anim -no-snapshot \
  -no-metrics -gpu swiftshader_indirect > "$tmp/emulator.log" 2>&1 &
emulator=$!

until_true 300 "started TV" booted
echo "The TV started after $SECONDS s."
# The package service can refuse for a moment after the start.
until_true 180 "installed app" installed
# As the launcher does: this also fails when the app isn't in the TV's menu.
"$adb" shell monkey -p "$package" -c android.intent.category.LEANBACK_LAUNCHER 1 > /dev/null
until_true 120 "first screen" shows "Connect to Flux"
if [ -n "${SCREENSHOT:-}" ]; then "$adb" exec-out screencap -p > "$SCREENSHOT"; fi
echo "$(basename "$apk") started and shows its first screen."
