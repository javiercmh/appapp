"""Verify the permissions, updater and provenance of built Chimera packages."""
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1]
sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
assert sdk, "Set ANDROID_HOME to the Android SDK"


def find_aapt():
    """The newest build-tools' aapt2 (or aapt): either can dump an APK's permissions."""
    versions = sorted(
        Path(sdk).glob("build-tools/*"),
        key=lambda path: tuple(int(part) for part in path.name.split(".") if part.isdigit()),
        reverse=True,
    )
    for name in ("aapt2", "aapt"):
        for version in versions:
            if (version / name).is_file():
                return version / name
    raise SystemExit(f"Neither aapt2 nor aapt found in {Path(sdk) / 'build-tools'}; install Android build-tools")


aapt = find_aapt()

shared = {
    node.attrib["{http://schemas.android.com/apk/res/android}name"]
    for node in ElementTree.parse(root / "runtime/src/main/AndroidManifest.xml").findall("uses-permission")
}
installer = "android.permission.REQUEST_INSTALL_PACKAGES"


def verify(path, flavor, receipt=False):
    github = flavor == "github"
    bundle = path.suffix == ".aab"
    with ZipFile(path) as archive:
        if bundle:
            manifest = archive.read("base/manifest/AndroidManifest.xml")
            has_permission = lambda name: name.encode() in manifest
        else:
            manifest = subprocess.check_output([aapt, "dump", "permissions", path], text=True)
            has_permission = lambda name: f"name='{name}'" in manifest
        for permission in shared:
            assert has_permission(permission), (path, permission)
        assert has_permission(installer) == github, path
        mode = json.loads(archive.read(("base/" if bundle else "") + "assets/chimera-bundle.json")).get("exactAlarms", "none")
        assert has_permission("android.permission.SCHEDULE_EXACT_ALARM") == (mode != "none"), (path, mode)
        assert has_permission("android.permission.USE_EXACT_ALARM") == (mode == "automatic"), (path, mode)
        dex = b"".join(archive.read(name) for name in archive.namelist() if name.endswith(".dex"))
        for name in ("ChimeraUpdates", "ChimeraUpdateSheet", "ChimeraUpdateBanner", "ChimeraUpdateBridge"):
            assert (f"Lcom/wynh/chimera/{name};".encode() in dex) == github, (path, name)
        if receipt:
            metadata = json.loads(archive.read(("base/" if bundle else "") + "assets/chimera-bundle.json"))
            recorded = json.loads(path.with_suffix(path.suffix + ".json").read_text())
            assert metadata["distribution"] == flavor, path
            assert metadata == {key: value for key, value in recorded.items() if key != "artifactSha256"}, path
            assert recorded["artifactSha256"] == hashlib.sha256(path.read_bytes()).hexdigest(), path
            for key, env in (("app2Revision", "APP2_REVISION"), ("subappRevision", "SUBAPP_REVISION")):
                if env in os.environ:
                    assert metadata[key] == os.environ[env], (path, key)
    print(f"{path.name}: runtime permissions and distribution-specific updater verified")


if len(sys.argv) > 1:
    for argument in sys.argv[1:]:
        path = Path(argument)
        flavor = "github" if path.name.endswith("-github.apk") else "store"
        if flavor == "store":
            assert path.name.endswith(("-store.aab", "-store.apk")), path
        verify(path, flavor, receipt=True)
else:
    for flavor in ("github", "store"):
        folder = root / "chimera-android/build/outputs/apk" / flavor / "debug"
        apk, = folder.glob("*.apk")
        verify(apk, flavor)
