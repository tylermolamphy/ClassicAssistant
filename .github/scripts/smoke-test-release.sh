#!/usr/bin/env bash
# Opens every screen of the minified release build on the connected device and fails if it
# crashes. Catches code that R8 removed but is needed, which tests of the debug build can't.
set -euo pipefail

SDK="${ANDROID_HOME:?}"
APP_ID=$(grep 'applicationId' app/build.gradle.kts | sed 's/.*"\(.*\)".*/\1/')
NAMESPACE=$(grep 'namespace' app/build.gradle.kts | sed 's/.*"\(.*\)".*/\1/')
TOOLS=$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 | sort -V | tail -1)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# A throwaway key: the real one is only used for published builds
env -u KEYSTORE_PATH ./gradlew assembleRelease
keytool -genkeypair -keystore "$WORK/key.jks" -storepass android -keypass android -alias smoke \
  -keyalg RSA -validity 1 -dname CN=smoke 2>/dev/null
"$TOOLS/zipalign" -f -p 4 app/build/outputs/apk/release/app-release-unsigned.apk "$WORK/aligned.apk"
"$TOOLS/apksigner" sign --ks "$WORK/key.jks" --ks-pass pass:android --out "$WORK/release.apk" "$WORK/aligned.apk"

adb uninstall "$APP_ID" >/dev/null 2>&1 || true
adb install "$WORK/release.apk"
for permission in READ_CALENDAR WRITE_CALENDAR RECORD_AUDIO; do
  adb shell pm grant "$APP_ID" "android.permission.$permission"
done

open_screen() {
  local name=$1
  shift
  adb logcat -c
  local result
  result=$(adb shell am start -W "$@")
  sleep 5
  if ! grep -q 'Status: ok' <<<"$result" || [ -z "$(adb shell pidof "$APP_ID" | tr -d '\r')" ] ||
    adb logcat -d -b crash | grep -q "$APP_ID"; then
    echo "::error::The release build failed to open: $name"
    echo "$result"
    adb logcat -d -b crash
    return 1
  fi
  echo "OK: $name"
}

open_screen "settings" -n "$APP_ID/$NAMESPACE.MainActivity"
open_screen "voice settings" -n "$APP_ID/$NAMESPACE.MainActivity" --activity-clear-task --ez voice_settings true
open_screen "share" -n "$APP_ID/$NAMESPACE.MainActivity" --activity-clear-task \
  -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT Lunch
open_screen "assistant" -n "$APP_ID/$NAMESPACE.assist.AssistActivity" -a android.intent.action.ASSIST
