import json
import plistlib
import shutil
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest import mock

CLI = Path(__file__).resolve().parents[1] / "chimera"
api = runpy.run_path(str(CLI))
STARTER = Path(__file__).resolve().parents[2] / "app/src/main/assets/starter_template"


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

    def test_exact_alarm_access_is_declared_only_when_configured(self):
        def staged(name):
            target = self.root / name
            bundle, _ = api["stage_android"](api["inspect_subapp"](self.source), target, "github")
            manifest = target / "AndroidManifest.xml"
            return bundle["exactAlarms"], manifest.read_text() if manifest.is_file() else None

        self.assertEqual(staged("default"), ("none", None))
        self.config["android"] = {"exactAlarms": "request"}
        self.save_inputs()
        mode, manifest = staged("request")
        self.assertIn("SCHEDULE_EXACT_ALARM", manifest)
        self.assertNotIn("USE_EXACT_ALARM", manifest)
        self.config["android"] = {"exactAlarms": "automatic"}
        self.save_inputs()
        mode, manifest = staged("automatic")
        self.assertIn('SCHEDULE_EXACT_ALARM" android:maxSdkVersion="32"', manifest)
        self.assertIn("USE_EXACT_ALARM", manifest)

    def test_compatibility_and_path_checks(self):
        self.config["minimumHostLevel"] = api["host_level"]() + 1
        self.save_inputs()
        with self.assertRaisesRegex(ValueError, "requires App² host level"):
            api["inspect_subapp"](self.source)
        self.config["source"] = {"folder": ".."}
        self.save_inputs()
        with self.assertRaisesRegex(ValueError, "inside the subapp checkout"):
            api["inspect_subapp"](self.source)


class IosTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.work = Path(self.temp.name)
        self.src = self.work / "src"
        shutil.copytree(STARTER, self.src)
        self.config = {
            "schema": 1,
            "source": {"folder": "src"},
            "identity": {
                "name": "Starter Demo",
                "android": {"applicationId": "com.example.starter"},
                "ios": {"bundleId": "com.example.starter-demo"},
            },
        }
        self.save()

    def save(self):
        (self.work / "chimera.json").write_text(json.dumps(self.config), encoding="utf-8")

    def explicit_seed_manifest(self, seeds):
        manifest = json.loads((self.src / "manifest.json").read_text(encoding="utf-8"))
        files = manifest["files"]
        manifest["app2Update"] = {
            "appId": "com.example.starter-demo",
            "minimumHostVersionCode": 1,
            "github": {"owner": "example", "repository": "starter-demo", "branch": "main"},
            "managedFiles": [name for name in files if name not in seeds],
            "seedFiles": sorted(seeds),
            "seedDefaults": seeds,
        }
        (self.src / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

    def test_validate_requires_the_selected_platform_identity(self):
        self.config["identity"].pop("ios")
        self.save()
        with self.assertRaisesRegex(ValueError, r"identity\.ios\.bundleId"):
            api["inspect_subapp"](self.work, "ios")
        self.config["identity"] = {"ios": {"bundleId": "com.example.starter-demo"}}
        self.save()
        self.assertEqual(api["inspect_subapp"](self.work, "ios")["application_id"], "com.example.starter-demo")
        with self.assertRaisesRegex(ValueError, r"identity\.android\.applicationId"):
            api["inspect_subapp"](self.work)

    def test_ios_version_is_normalized_to_three_numeric_components(self):
        self.assertEqual(api["ios_bundle_version"]("3.1"), "3.1.0")
        self.assertEqual(api["ios_bundle_version"]("2.0.4-beta.1"), "2.0.4")
        with self.assertRaisesRegex(ValueError, "numeric release version"):
            api["ios_bundle_version"]("next")

    @unittest.skipUnless(shutil.which("xcodegen"), "XcodeGen not installed")
    def test_stage_ios_project_packages_seed_defaults_and_orientation(self):
        self.config["identity"]["name"] = "Starter // $Demo"
        self.config["ui"] = {"orientation": "landscape", "settingsEntry": "button"}
        self.config["signing"] = {"android": "PRIVATE_*"}
        self.save()
        (self.src / "data" / "entries.json").write_text('[{"note":"personal record"}]', encoding="utf-8")
        self.explicit_seed_manifest({"data/entries.json": []})

        project = self.work / "ios"
        api["stage_ios"](self.work, project)
        self.assertTrue((project / "Chimera.xcodeproj" / "project.pbxproj").is_file())
        self.assertTrue((project / "SubappPayload" / "index.html").is_file())
        self.assertEqual((project / "SubappPayload" / "data" / "entries.json").read_text(encoding="utf-8"), "[]\n")
        host = api["read_object"](project / "HostConfig.json")
        self.assertEqual(host["identity"]["name"], "Starter // $Demo")
        self.assertEqual(host["appId"], "com.example.starter-demo")
        self.assertEqual(host["ui"], {"orientation": "landscape", "settingsEntry": "integrated"})
        self.assertNotIn("signing", host)
        identity = (project / "Identity.xcconfig").read_text(encoding="utf-8")
        self.assertIn("CHIMERA_NAME = Starter $(CHIMERA_SLASH)$(CHIMERA_SLASH) $(CHIMERA_DOLLAR)Demo$()\n", identity)
        with (project / "Standalone" / "Info.plist").open("rb") as plist_file:
            plist = plistlib.load(plist_file)
        self.assertEqual(plist["UISupportedInterfaceOrientations"], [
            "UIInterfaceOrientationLandscapeLeft", "UIInterfaceOrientationLandscapeRight",
        ])
        self.assertEqual(plist["UISupportedInterfaceOrientations~ipad"], plist["UISupportedInterfaceOrientations"])

        (project / "SubappPayload" / "outdated.js").touch()
        api["stage_ios"](self.work, project)
        self.assertFalse((project / "SubappPayload" / "outdated.js").exists())
        with self.assertRaisesRegex(ValueError, "Choose an empty directory"):
            api["stage_ios"](self.work, self.src)

    def test_build_ios_invokes_the_selected_destination_and_signing(self):
        cases = (
            ({}, "generic/platform=iOS Simulator", "CODE_SIGNING_ALLOWED=NO", "build", "Debug-iphonesimulator/Chimera.app"),
            ({"device": True}, "generic/platform=iOS", "CODE_SIGNING_ALLOWED=NO", "build", "Debug-iphoneos/Chimera.app"),
            ({"device": True, "development_team": "EXAMPLETEAM"}, "generic/platform=iOS",
             "DEVELOPMENT_TEAM=EXAMPLETEAM", "build", "Debug-iphoneos/Chimera.app"),
            ({"archive": True, "development_team": "EXAMPLETEAM"}, "generic/platform=iOS",
             "DEVELOPMENT_TEAM=EXAMPLETEAM", "archive", "com.example.starter-demo.xcarchive"),
        )
        build_ios = api["build_ios"]
        for flags, destination, signing, action, output in cases:
            with self.subTest(flags=flags), tempfile.TemporaryDirectory() as tmp:
                output_dir = Path(tmp)
                app_dir = output_dir / "com.example.starter-demo"
                products = app_dir / "ios" / "DerivedData" / "Build" / "Products"
                artifact = (app_dir if action == "archive" else products) / output
                artifact.mkdir(parents=True)
                with (
                    mock.patch.dict(build_ios.__globals__["os"].environ, {"CHIMERA_IOS_DEVELOPMENT_TEAM": ""}),
                    mock.patch.dict(build_ios.__globals__, {"stage_ios": mock.Mock()}) as _,
                    mock.patch.object(build_ios.__globals__["subprocess"], "run") as run,
                ):
                    _info, result = build_ios(self.work, output_dir, **flags)
                self.assertEqual(result, artifact)
                command = run.call_args.args[0]
                self.assertEqual(command[command.index("-destination") + 1], destination)
                self.assertIn(signing, command)
                self.assertEqual(command[-1], action)
                if action == "archive":
                    self.assertEqual(command[command.index("-archivePath") + 1], str(artifact))
