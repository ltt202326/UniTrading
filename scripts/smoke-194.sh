#!/usr/bin/env bash
set -euo pipefail
mkdir -p evidence
adb shell wm size 1080x2160
adb shell wm density 400
adb install -g dist/UniTrading-1.9.4-replay-test.apk
adb install -g dist/tests.apk
adb shell pm list instrumentation
adb logcat -b crash -c
suite=com.unitrading.android
tests="$suite.AppearanceUiTest#activationAndLoginReturnWithBundledReplay,$suite.AppearanceUiTest#restoredActivationOpensBrokerLogin,$suite.AppearanceUiTest#returningFromTradovateLoginOpensTheChart,$suite.AndroidCredentialStoreTest#encryptedSessionSurvivesRecreationAndRejectsTampering,$suite.AndroidCredentialStoreTest#licenseRecordUsesItsOwnFileAndKey,$suite.LoginWebViewRequirementsTest"
activation="$(sed -n 's/^[*][*]Activation code[*][*] `\([a-zA-Z0-9]*\)`$/\1/p' docs/release-notes.md | head -n1)"
test -n "$activation"
adb shell am instrument -w -r -e activation "$activation" -e class "$tests" com.unitrading.demo.credentialtest.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/instrumentation.txt
adb logcat -b crash -d -v brief > evidence/crashes.txt
if grep -E 'com.unitrading|FATAL EXCEPTION|Fatal signal' evidence/crashes.txt; then exit 1; fi
python3 - <<'PY'
from pathlib import Path
import re
s=Path('evidence/instrumentation.txt').read_text()
for test in ('activationAndLoginReturnWithBundledReplay','restoredActivationOpensBrokerLogin','returningFromTradovateLoginOpensTheChart','licenseRecordUsesItsOwnFileAndKey','encryptedSessionSurvivesRecreationAndRejectsTampering','aWebViewWithoutProfilesCanStillLogIn','theMessageNamesWhatIsMissingAndTheWebView'):
    assert 'test='+test in s, test
assert 'OK (' in s and len(re.findall('INSTRUMENTATION_STATUS_CODE: 0',s)) >= 7
assert not re.search('FAILURES|Process crashed|INSTRUMENTATION_STATUS_CODE: -|shortMsg=',s)
print('All requested cases ran and no app crash was recorded')
PY
