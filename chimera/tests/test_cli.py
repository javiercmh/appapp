import json
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest

CLI = Path(__file__).resolve().parents[1] / "chimera"
api = runpy.run_path(str(CLI))


class PackageTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "subapp"
        self.source.mkdir()
        (self.source / "data").mkdir()
        (self.source / "index.html").write_text("<html>Test</html>", encoding="utf-8")
        (self.source / "data/personal.json").write_text('{"private": true}', encoding="utf-8")
        self.config = {
            "schema": 1,
            "identity": {"name": "Chimera 🐉", "android": {"applicationId": "test.example.app"}},
            "signing": {"android": "APPAPP_RELEASE_*"},
        }
        self.manifest = {
            "version": "1.2.3",
            "files": ["index.html", "manifest.json", "data/personal.json"],
            "app2Update": {
                "appId": "test.example.publisher",
                "minimumHostVersionCode": 1,
                "github": {"owner": "example", "repository": "app", "branch": "main"},
                "managedFiles": ["index.html", "manifest.json"],
                "seedFiles": ["data/personal.json"],
                "seedDefaults": {"data/personal.json": {}},
            },
        }
        self.save_inputs()

    def save_inputs(self):
        (self.source / "chimera.json").write_text(json.dumps(self.config), encoding="utf-8")
        (self.source / "manifest.json").write_text(json.dumps(self.manifest), encoding="utf-8")

    def git(self, *args):
        return subprocess.check_output(["git", "-C", str(self.source), *args], text=True, stderr=subprocess.DEVNULL).strip()

    def test_pins_both_sources_and_replaces_private_seed_data(self):
        self.git("init")
        self.git("add", "index.html", "manifest.json", "chimera.json")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-m", "fixture")
        info = api["inspect_subapp"](self.source)
        revision = self.git("rev-parse", "HEAD")
        staged = self.root / "stage"
        bundle, props = api["stage_android"](info, staged, "github", True, 24, "a" * 40, revision)
        self.assertEqual(bundle["subappRevision"], revision)
        self.assertEqual(bundle["app2Revision"], "a" * 40)
        self.assertEqual(bundle["distribution"], "github")
        self.assertNotIn("capabilities", bundle)
        self.assertEqual(json.loads((staged / "assets/subapp/data/personal.json").read_text()), {})
        self.assertIn(r"\ud83d\udc09", (staged / "build.properties").read_text())
        self.assertEqual(props["applicationId"], "test.example.app.dev")
        self.assertEqual(props["versionCode"], 24)
        self.assertEqual(props["signingPrefix"], "APPAPP_DEV_")

    def test_bundle_without_app2_update_gets_the_unlinked_placeholder_source(self):
        del self.manifest["app2Update"]
        self.save_inputs()
        info = api["inspect_subapp"](self.source)
        target = self.root / "payload"
        api["stage_payload"](info, "test.example.publisher", target)
        staged = json.loads((target / "manifest.json").read_text())["app2Update"]
        # ChimeraUpdates.isUnlinkedSource recognizes exactly this source and never polls it.
        self.assertEqual(staged["github"], {"owner": "chimera", "repository": "bundled", "branch": "main"})

    def test_rejects_untracked_package_commit_and_mismatched_pin(self):
        self.git("init")
        self.git("add", "chimera.json")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-m", "fixture")
        with self.assertRaisesRegex(ValueError, "expected pinned commit"):
            api["require_revision"](self.source, "0" * 40, "Subapp")
        with self.assertRaisesRegex(ValueError, "must be tracked"):
            api["stage_android"](api["inspect_subapp"](self.source), self.root / "stage", "store",
                                 subapp_sha=self.git("rev-parse", "HEAD"))

    def test_compatibility_and_path_checks(self):
        self.config["minimumHostLevel"] = api["host_level"]() + 1
        self.save_inputs()
        with self.assertRaisesRegex(ValueError, "requires App² host level"):
            api["inspect_subapp"](self.source)
        self.config["source"] = {"folder": ".."}
        self.save_inputs()
        with self.assertRaisesRegex(ValueError, "inside the subapp checkout"):
            api["inspect_subapp"](self.source)
