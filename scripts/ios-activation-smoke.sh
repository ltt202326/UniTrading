#!/usr/bin/env bash
set -euo pipefail
test -n "${UNITRADING_LICENSE_KEY:-}"
smoke_dir="${RUNNER_TEMP:?}/ios-activation"
mkdir -p "$smoke_dir"
device="$(xcrun simctl list devices available -j | python3 -c 'import json,sys; print(next(x["udid"] for k,v in json.load(sys.stdin)["devices"].items() if "iOS" in k for x in v if "iPhone" in x["name"]))')"
entitlements="$smoke_dir/Keychain.entitlements"
python3 - "$entitlements" <<'PY'
import plistlib, sys
from pathlib import Path
Path(sys.argv[1]).write_bytes(plistlib.dumps({"keychain-access-groups": ["CI.com.unitrading.demo"]}))
PY
env -u UNITRADING_LICENSE_KEY xcodebuild build-for-testing -project iosApp/iosApp.xcodeproj -scheme iosApp \
    -sdk iphonesimulator -configuration Release -destination "id=$device" -derivedDataPath "$smoke_dir/build" \
    ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGN_STYLE=Manual CODE_SIGN_IDENTITY=- CODE_SIGN_ENTITLEMENTS="$entitlements"
test_config="$(find "$smoke_dir/build/Build/Products" -maxdepth 1 -name '*.xctestrun' -print -quit)"
test -f "$test_config"
trap 'rm -f "$test_config"' EXIT
python3 - "$test_config" <<'PY'
import os, plistlib, sys
from pathlib import Path

path = Path(sys.argv[1])
config = plistlib.loads(path.read_bytes())
targets = [target for item in config.get("TestConfigurations", []) for target in item.get("TestTargets", [])]
if not targets:
    targets = [val for val in config.values() if isinstance(val, dict) and "TestBundlePath" in val]
target = next(target for target in targets if "ActivationUITests.xctest" in target.get("TestBundlePath", ""))
target.setdefault("EnvironmentVariables", {})["UNITRADING_LICENSE_KEY"] = os.environ["UNITRADING_LICENSE_KEY"]
path.write_bytes(plistlib.dumps(config))
PY
xcrun simctl boot "$device" || true
xcrun simctl bootstatus "$device" -b
env -u UNITRADING_LICENSE_KEY xcodebuild test-without-building -xctestrun "$test_config" -destination "id=$device" \
    -parallel-testing-enabled NO -only-testing:ActivationUITests/ActivationSmokeTests
