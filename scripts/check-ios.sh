#!/bin/bash
# Non-interactive checks. Does not boot a simulator, sign or contact AI providers.
set -euo pipefail
cd "$(dirname "$0")/.."
export LINGOMAGE_ROOT="${LINGOMAGE_ROOT:-$PWD/../lingomage}"
./chimera/chimera validate "$LINGOMAGE_ROOT" --platform ios
python3 -B -m unittest discover -s chimera/tests
(cd chimera-ios && swift test)
./chimera/chimera build "$LINGOMAGE_ROOT" --platform ios --output chimera/out/check
cd chimera/out/check/com.wynh.lingomage/ios
xcodebuild -quiet -scheme Chimera -destination 'generic/platform=iOS Simulator' \
    -derivedDataPath DerivedData build-for-testing CODE_SIGNING_ALLOWED=NO
python3 - <<'PY'
import json
import plistlib
from pathlib import Path

app = Path("DerivedData/Build/Products/Debug-iphonesimulator/Chimera.app")
config = json.loads((app / "HostConfig.json").read_text())
info = plistlib.loads((app / "Info.plist").read_bytes())
assert info["CFBundleIdentifier"] == config["appId"] == "com.wynh.lingomage"
assert info["CFBundleDisplayName"] == config["name"]
# A file input offers Take Photo; iOS ends an app that opens the camera without this text.
assert info["NSCameraUsageDescription"]
assert (app / "PrivacyInfo.xcprivacy").is_file()
assert (app / "Assets.car").is_file()
payload = app / "SubappPayload"
for path in config["files"]:
    assert (payload / path).is_file(), path
update = json.loads((payload / "manifest.json").read_text())["app2Update"]
for path in update["seedFiles"]:
    assert json.loads((payload / path).read_text()) == update["seedDefaults"][path], path
print("Verified LingoMage identity, privacy manifest, assets, payload and empty learner data.")
PY
