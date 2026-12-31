#!/usr/bin/env bash
# Starts an Android 16 emulator, runs the tests in app/src/androidTest, then installs and opens the
# shrunk release build. Only tools from the Android SDK are used.
set -euo pipefail

TOOLS=$(dirname "$(ls "$ANDROID_HOME"/cmdline-tools/*/bin/sdkmanager | head -1)")
ADB="$ANDROID_HOME/platform-tools/adb"
IMAGE="system-images;android-36;google_apis;x86_64"

# Without this the emulator has to work out every instruction and takes far too long.
echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm.rules > /dev/null
sudo udevadm control --reload-rules
sudo udevadm trigger --name-match=kvm

yes | "$TOOLS/sdkmanager" --licenses > /dev/null || true
"$TOOLS/sdkmanager" --install platform-tools emulator "$IMAGE" > /dev/null
export ANDROID_AVD_HOME="$HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | "$TOOLS/avdmanager" create avd --force --name kiri --package "$IMAGE" --device pixel_6 > /dev/null

"$ANDROID_HOME/emulator/emulator" -avd kiri -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 3072 > emulator.log 2>&1 &
trap '"$ADB" emu kill > /dev/null 2>&1 || true' EXIT

timeout 600 "$ADB" wait-for-device || { echo "::error::The emulator did not start."; tail -40 emulator.log; exit 1; }
for _ in $(seq 1 150); do
  [ "$("$ADB" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = "1" ] && break
  sleep 4
done
[ "$("$ADB" shell getprop sys.boot_completed | tr -d '\r')" = "1" ] || { echo "::error::Android did not finish starting."; tail -40 emulator.log; exit 1; }
sleep 10
# The screen stays on, and nothing keeps moving: the tool that reads the screen waits for it to be still.
"$ADB" shell svc power stayon true
"$ADB" shell wm dismiss-keyguard
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  "$ADB" shell settings put global "$scale" 0
done

echo "== Tests on the emulator"
"$ADB" install -r -t "$(ls app/build/outputs/apk/debug/*.apk | head -1)"
"$ADB" install -r -t "$(ls app/build/outputs/apk/androidTest/debug/*.apk | head -1)"
"$ADB" logcat -c || true
"$ADB" shell am instrument -w app.kiri.email.test/androidx.test.runner.AndroidJUnitRunner | tee tests.log
# "am instrument" also ends well when a test fails or the app crashes, so the result is read.
if ! grep -q '^OK (' tests.log; then
  "$ADB" logcat -d -s AndroidRuntime:E TestRunner:* | tail -80
  echo "::error::A test failed on the emulator."
  exit 1
fi

echo "== The shrunk release build opens"
"$ADB" uninstall app.kiri.email > /dev/null
"$ADB" install -r "$(ls app/build/outputs/apk/release/*.apk | head -1)"
"$ADB" logcat -c || true
"$ADB" shell am start -W -n app.kiri.email/.MainActivity
sleep 20
"$ADB" logcat -d > app.log
if grep -A 30 'FATAL EXCEPTION' app.log || grep 'Could not open storage' -A 20 app.log || [ -z "$("$ADB" shell pidof app.kiri.email)" ]; then
  echo "::error::The release build did not open."
  exit 1
fi
# Reading the screen can fail for a moment on a busy machine, so it gets several tries.
shown=no
for _ in $(seq 1 12); do
  "$ADB" exec-out uiautomator dump /dev/tty > screen.xml 2>&1 || true
  if grep -q 'Add account' screen.xml; then shown=yes; break; fi
  sleep 5
done
if [ "$shown" = no ]; then
  head -c 3000 screen.xml
  "$ADB" shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' || true
  echo "::error::The first screen did not show."
  exit 1
fi
echo "The release build shows its first screen."
