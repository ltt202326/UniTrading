#!/usr/bin/env bash
# Disposable test runner only. No accounts, production keys or trade submissions.
set -euo pipefail
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb shell getprop ro.build.version.sdk
check_crashes() {
    adb logcat -b crash -d > "$RUNNER_TEMP/crashes.txt"
    adb logcat -b events -d 'am_crash:I' 'am_anr:I' '*:S' > "$RUNNER_TEMP/events.txt"
    if grep -Fq 'com.unitrading.demo' "$RUNNER_TEMP/crashes.txt" "$RUNNER_TEMP/events.txt"; then
        grep -E 'FATAL EXCEPTION|Caused by:|at com\.unitrading\.' "$RUNNER_TEMP/crashes.txt" | head -40 || true
        echo '::error::Crash or ANR in application'
        return 1
    fi
    echo "PASS no package crash or ANR recorded"
}
trap check_crashes EXIT
if [ "$CASE" = "tablet" ]; then
    pkg=com.unitrading.demo.credentialtest
    adb install -r -t mobile/standard.apk
    adb install -r -t mobile/instrumentation.apk
    adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
    adb logcat -b crash -c
    adb shell wm density 320
    for size in 2560x1600 1600x2560; do
        adb shell am force-stop "$pkg"
        adb shell wm size "$size"
        sleep 4
        adb shell am instrument -w -e class com.unitrading.android.TabletWindowBoundsTest "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/result"
        grep -Fq 'OK (1 test)' "$RUNNER_TEMP/result"
        echo "PASS tablet workspace $size"
    done
else
    python3 scripts/test-android-activation.py mobile/candidate.apk
    pkg=com.unitrading.demo
    adb shell input keyevent KEYCODE_HOME
    sleep 3
    adb shell am start -W -n "$pkg/com.unitrading.android.MainActivity"
    sleep 4
    for size in 1920x1080 1080x2400; do
        adb shell wm size "$size"
        sleep 7
        adb shell pidof "$pkg"
        adb shell dumpsys window windows > "$RUNNER_TEMP/window"
        adb shell dumpsys activity activities > "$RUNNER_TEMP/activities"
        grep -E '(mCurrentFocus|mFocusedApp|mResumedActivity|topResumedActivity).*com.unitrading.demo/' "$RUNNER_TEMP/window" "$RUNNER_TEMP/activities" | head -8
        echo "PASS resumed and resized $size"
    done
fi
check_crashes
trap - EXIT
