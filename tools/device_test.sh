#!/usr/bin/env bash
# Runs the on-device tests on the connected emulator and collects the pictures they take.
adb push tools/fetch.sh /data/local/tmp/fetch.sh
CI_TITLE="Device tests" tools/ci.sh ./gradlew :app:connectedDebugAndroidTest --console=plain
status=$?
mkdir -p shots && adb pull /sdcard/Download/spycheck/. shots/ || true
if [ $status -ne 0 ]; then
  adb logcat -d -s MonitorService Vpn AndroidRuntime:E TestRunner Cloud Push Billing | tail -n 120
  echo "--- system ---"
  adb logcat -d '*:W' | grep -E 'Binder|UiAutomation|curl|fetch\.sh|lowmemory|FATAL' | tail -n 40
  exit $status
fi

# The tests use the debug build. People get the shrunk release build, so open that one too and
# wait until it shows the result of its first scan.
adb uninstall app.spycheck
adb install app/build/outputs/apk/release/app-release.apk || exit 1
adb logcat -c
adb shell am start -W -n app.spycheck/.MainActivity
for i in $(seq 20); do
  sleep 2
  adb shell uiautomator dump /sdcard/window.xml > /dev/null 2>&1
  if adb shell cat /sdcard/window.xml | grep -q 'Check again'; then echo "The release build works."; exit 0; fi
done
echo "::error title=Release build::It did not show a scan result. $(adb logcat -d -s AndroidRuntime:E | tail -n 15 | tr '\n' ' ')"
exit 1
