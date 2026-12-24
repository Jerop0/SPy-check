#!/usr/bin/env bash
# Runs the on-device tests on the connected emulator and collects the pictures they take.
adb push tools/fetch.sh /data/local/tmp/fetch.sh
CI_TITLE="Device tests" tools/ci.sh ./gradlew :app:connectedDebugAndroidTest --console=plain
status=$?
mkdir -p shots && adb pull /sdcard/Download/spycheck/. shots/ || true
if [ $status -ne 0 ]; then adb logcat -d -t 400 '*:W' | grep -iE 'spycheck|AndroidRuntime' | tail -n 80; fi
exit $status
