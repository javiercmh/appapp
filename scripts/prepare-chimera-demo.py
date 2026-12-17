"""Generate the Android parity fixture from this checkout's Starter Demo."""
import json
import shutil
import subprocess
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[1]
source = root / "app/src/main/assets/starter_template"
assets = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "chimera-android/build/starter-demo/assets"
workspace = assets / "subapp"
shutil.rmtree(workspace, ignore_errors=True)
manifest = json.loads((source / "manifest.json").read_text())
files = manifest["files"]
for name in files:
    target = workspace / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source / name, target)
manifest["app2Update"] = {
    "appId": "com.wynh.chimera.demo",
    "minimumHostVersionCode": 1,
    "github": {"owner": "example", "repository": "starter-demo", "branch": "main"},
    "managedFiles": [name for name in files if not name.startswith("data/")],
    "seedFiles": [name for name in files if name.startswith("data/")],
}
(workspace / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
(assets / "chimera-bundle.json").write_text(json.dumps({
    "appId": "com.wynh.chimera.demo",
    "subappUuid": "31db71eb-e33f-538c-93c0-126f50261ab8",
    "name": manifest["name"],
    "version": manifest["version"],
    "commit": commit,
    "settingsEntry": "integrated",
    "files": files,
}), encoding="utf-8")
