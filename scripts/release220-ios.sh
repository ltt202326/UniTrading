#!/usr/bin/env bash
# Run from the repository root on an Apple Silicon Mac.
set -euo pipefail
artifacts="${IOS_ARTIFACT_DIR:?IOS_ARTIFACT_DIR is required}"
mkdir -p "$artifacts"
device=$(xcrun simctl list devices available -j | python3 -c '
import json,sys
devices=json.load(sys.stdin)["devices"]
versions=sorted((k for k in devices if ".iOS-" in k), key=lambda k: tuple(map(int, k.split(".iOS-")[1].split("-"))), reverse=True)
runtime,phone=next((k,x) for k in versions for x in devices[k] if "iPhone" in x["name"])
print(runtime,phone["name"],file=sys.stderr)
print(phone["udid"])')
# Simulator-only Keychain group; never use it for device distribution. Xcode
# links simulator entitlements into the executable's __entitlements section and
# signs ad hoc without them. Restricted entitlements inside an ad hoc signature
# make the simulator refuse to launch the app.
entitlements="$artifacts/ios-ci.entitlements"
python3 - "$entitlements" <<'PY'
import plistlib, sys
from pathlib import Path
Path(sys.argv[1]).write_bytes(plistlib.dumps({'keychain-access-groups': ['CI.com.unitrading.demo']}))
PY
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -sdk iphonesimulator -configuration Release -destination "id=$device" -derivedDataPath "$artifacts/ios-build" ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGN_STYLE=Manual CODE_SIGN_IDENTITY=- CODE_SIGN_ENTITLEMENTS="$entitlements" build
app="$artifacts/ios-build/Build/Products/Release-iphonesimulator/UniTrading.app"
if ! otool -l "$app/UniTrading" | grep 'sectname __entitlements'; then
  echo "::error::Simulator entitlements were not linked into the app executable"
  exit 1
fi
# Use a clean simulator and the same replay-data location as Payload/UniTrading.app.
test -d "$app/PlugIns/UniTradingWidgets.appex"
test "$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' "$app/Info.plist")" = 2.2.0
python3 scripts/release-replay-data.py stage "$artifacts/replay-data"
cp -R "$artifacts/replay-data" "$app/"
codesign --force --sign - --preserve-metadata=identifier,entitlements "$app"
codesign --verify --deep --strict "$app"
xcrun simctl bootstatus "$device" -b
xcrun simctl install "$device" "$app"
bundle=com.unitrading.demo
installed=$(xcrun simctl get_app_container "$device" "$bundle" app)
diff -r "$artifacts/replay-data" "$installed/replay-data"
echo 'PASS all 16 archives installed unchanged'
for n in 1 2; do
  output=$(xcrun simctl launch "$device" "$bundle")
  echo "$output"
  pid=$(printf "%s\n" "$output" | awk '/com.unitrading.demo:/ {print $2}')
  [[ "$pid" =~ ^[0-9]+$ ]]
  for delay in 5 10 20; do
    sleep "$delay"
    ps -p "$pid" -o comm= | grep -F 'UniTrading'
  done
  xcrun simctl io "$device" screenshot "$artifacts/launch-$n.png"
  xcrun simctl terminate "$device" "$bundle"
  echo "PASS Release launch $n stayed alive for 35 seconds"
done
