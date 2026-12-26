# Android runtime parity

App² Stable, GitHub chimeras, and store chimeras use the Android runtime from the same
App² checkout. A chimera gives the bundled web app its own Android application ID and
its own Android permission settings. The GitHub flavor includes the chimera updater.
Store builds receive updates from their distributor.

From the App² repository, generate the Starter Demo bundle and build both debug variants:

```sh
./gradlew :chimera-android:assembleGithubDebug :chimera-android:assembleStoreDebug
python3 scripts/check-chimera-artifacts.py
```

The artifact check reads the merged permissions and inspects the APK bytecode for the
Chimera updater. The repository's Checks workflow also runs the same instrumented
Starter Demo test against App² Stable and both flavors. It exercises workspace storage,
notification delivery, AI with a fake provider, Android sharing, and the Save as picker.

The [vision plan](VISION_PLAN.md) tracks release packaging, signing and distribution.

## One window

A chimera shows its page in one place. Two pages over one workspace overwrite each other's changes,
and only one can hold the AI session.

`ChimeraMainActivity` keeps the one instance that shows the page. When an intent would start another
(a document or new-task flag while the app is in the background, a link while a file picker is open,
an old Recents entry), the new instance closes before it reads the workspace or loads anything: it
brings the open instance's task to the front and passes on a settings request. Without an open
instance, a page started inside another app's task moves to the chimera's own task, where the app
icon can reach it. A running AI request's notification still returns with the launcher intent, which
starts no new instance.

`launchMode="singleTask"` is not used, because reopening the app from its icon could then close a
file picker, Save as or sign-in screen above the page.

## Exact alarms

Reminders work without special access and arrive approximately. A subapp that needs the exact time sets
`"android": {"exactAlarms": "request"}` (the user grants Alarms & reminders) or `"automatic"` (granted at
install on Android 13+, with `request` behaviour on Android 12) in `chimera.json`; the default `none` declares
no exact-alarm permission. Google Play permits `automatic` (`USE_EXACT_ALARM`) only for apps whose core
function is an alarm, timer or calendar, so use `request` for other store builds.

## Build a subapp

Run the builder from the App² checkout. It validates the subapp's `chimera.json` against
[the schema](../chimera/schema/chimera.schema.json). The subapp manifest supplies the
runtime compatibility minimum, file inventory, publisher and GitHub source. Release
packages replace mutable files with the declared `app2Update.seedDefaults`.

```sh
./chimera/chimera validate ../lingomage --platform android
./chimera/chimera build ../lingomage --platform android --flavor github
./chimera/chimera build ../lingomage --platform android --flavor store
./chimera/chimera build ../lingomage --platform android --flavor github --dev --dev-build 42
```

Debug builds produce installable APKs. Add `--release --app2-revision SHA --subapp-revision SHA`
with two clean checkouts at those exact commits to produce the signed release APK or store
AAB. Use a tested Stable commit for Stable builds and a tested Dev commit for Dev builds.
A release also needs signing variables matching the prefix in `chimera.json`, with the
suffixes `STORE_FILE`, `STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. The build reads
`CHIMERA_SIGNING_` variables first when supplied, so CI can use different keys for GitHub
and store distribution. Use the existing signing identity for an already released app.
Every package carries a JSON receipt alongside the artifact with both commit SHAs and
the artifact SHA-256. Use `--output` to choose a destination.

## Test a real update

Run this on the emulator after changing the updater. It updates a disposable app from an older
release to the subapp's current `main`, over the real GitHub repository. LingoMage is the example;
any subapp with a `chimera.json` works.

1. Clone the subapp into a temporary folder at an older release tag, and give it its own application
   ID so it cannot touch an installed app. Do not end the ID in `.dev`: that selects the Dev track.
   ```sh
   git clone ../lingomage "$TMP/lingomage" && git -C "$TMP/lingomage" checkout v1.16.0
   sed -i '' 's/"com.wynh.lingomage"/"com.wynh.lingomage.updtest"/' "$TMP/lingomage/chimera.json"
   ```
2. Build it with this checkout and install the debug APK:
   ```sh
   ./chimera/chimera build "$TMP/lingomage" --platform android --flavor github --output "$TMP/out"
   adb -s <serial> install -t "$TMP"/out/*/*-github.apk
   ```
3. Open the app and check for updates. The sheet must offer the new version while
   `adb -s <serial> shell run-as com.wynh.lingomage.updtest ls cache/chimera-update` finds no download.
4. Tap Update. The page reloads, `version` in `files/subapps/<id>/workspace/manifest.json` is the
   new one and `cache/chimera-update` is empty.
5. Uninstall the test app and delete the temporary folder. It has updated itself and holds the
   updater it was built with, so build a new one for the next test.

## Release from a subapp repository

Call [the reusable release workflow](../.github/workflows/chimera.yml) from a tag workflow
in the subapp repository. Pin the caller's `uses` ref to a reviewed App² workflow commit
and pass a tested runtime SHA for each track. Configure base64-encoded keystores and their
passwords as repository secrets. The GitHub keystore secrets are required; the four
`store-*` secrets are optional, and without them the workflow skips the signed store bundle
with a warning and still publishes the GitHub APK.
A build that stops because a dependency download was refused or failed is retried once
after a minute; callers get this only once their pin includes it.

Release precondition: the workflow checks with `merge-base --is-ancestor` that the App²
revision belongs to the track of the tag. A stable `vX.Y.Z` release needs `APP2_STABLE_SHA`
to be on App² `main`, so merge App² `dev` into `main` first. A `chimera-dev-N` release needs
`APP2_DEV_SHA` to be on App² `dev`. The subapp commit must likewise be on the subapp's
`main` or `dev`.

See [LingoMage's tag workflow](https://github.com/javiercmh/lingomage/blob/dev/.github/workflows/chimera.yml)
for a caller with separate Stable, Dev, and store signing keys. It resolves annotated
and lightweight tags to their underlying commit and runs the corresponding job only
after that track's runtime SHA is configured. The reusable workflow verifies that both
commits belong to the selected track and checks the signed artifacts before attaching them.


A `vX.Y.Z` tag publishes the GitHub APK and store AAB as release assets. A
`chimera-dev-N` tag publishes the Dev APK as a prerelease. The GitHub variant reviews
content updates in the subapp when it uses the update bridge. The native update sheet
is available as a fallback. Content updates follow the installed repository and track.
A check downloads no package files: it reads the branch's newest commit, that commit's
`manifest.json`, the release feed and, when there is an update to review, GitHub's listing of
the commit's files. The content is downloaded only after the user taps Update, without
the files the workspace already holds. If the listing fails, the review leaves out `files` and
the install downloads everything.
A changed publisher ID or repository is allowed but never silent: the review reports it
as `identityChange` (and `otherRepository`), the update sheet asks for confirmation, and
after the install later checks follow the new source. A new APK installs its bundled files
unless the installed content is newer: a later version, or a later commit of the same version
(`commitTime` in the bundle against the recorded time of the in-place update). The first launch
of a new APK checks for updates at once, so content that needed it is offered then. A bundle whose subapp declares no
`app2Update` is not linked to any update source and never contacts GitHub. The store
variant leaves out both update paths.
