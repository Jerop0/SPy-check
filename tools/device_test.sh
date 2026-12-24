#!/usr/bin/env bash
# Runs the on-device tests on the connected emulator and collects the pictures they take.
adb push tools/fetch.sh /data/local/tmp/fetch.sh
CI_TITLE="Device tests" tools/ci.sh ./gradlew :app:connectedDebugAndroidTest --console=plain
status=$?
mkdir -p shots && adb pull /sdcard/Download/spycheck/. shots/ || true
if [ $status -ne 0 ]; then adb logcat -d -s MonitorService Vpn AndroidRuntime:E TestRunner Cloud Push Billing | tail -n 120
  echo "--- system ---"; adb logcat -d '*:W' | grep -E 'Binder|UiAutomation|curl|fetch\.sh|lowmemory|FATAL' | tail -n 40; fi
exit $status
