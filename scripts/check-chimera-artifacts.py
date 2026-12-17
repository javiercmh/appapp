"""Check OS permissions and updater code in the built Android parity APKs."""
import os
import subprocess
from pathlib import Path
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1]
sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
assert sdk, "Set ANDROID_HOME to the Android SDK"
aapt = max(Path(sdk).glob("build-tools/*/aapt"), key=lambda path: tuple(int(part) for part in path.parent.name.split(".") if part.isdigit()))
runtime_manifest = root / "runtime/src/main/AndroidManifest.xml"
from xml.etree import ElementTree

shared = {
    node.attrib["{http://schemas.android.com/apk/res/android}name"]
    for node in ElementTree.parse(runtime_manifest).findall("uses-permission")
}
installer = "android.permission.REQUEST_INSTALL_PACKAGES"
for flavor in ("github", "store"):
    folder = root / "chimera-android/build/outputs/apk" / flavor / "debug"
    apk, = folder.glob("*.apk")
    manifest = subprocess.check_output([aapt, "dump", "permissions", apk], text=True)
    for permission in shared:
        assert f"name='{permission}'" in manifest, (flavor, permission)
    github = flavor == "github"
    assert (f"name='{installer}'" in manifest) == github, flavor
    with ZipFile(apk) as archive:
        dex = b"".join(archive.read(name) for name in archive.namelist() if name.endswith(".dex"))
    for name in ("ChimeraUpdates", "ChimeraUpdateSheet", "ChimeraUpdateBanner"):
        assert (f"Lcom/wynh/chimera/{name};".encode() in dex) == github, (flavor, name)
    print(f"{flavor}: runtime permissions and distribution-specific updater verified")
