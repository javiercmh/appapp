# iOS chimeras

## Build and test

Run everything from the App² repository root; the iOS host is built from the same checkout
as the Android runtime and needs no submodule or version pin. The minimum deployment target is
iOS 17. The Swift package and the Xcode templates are in [`chimera-ios/`](../chimera-ios/README.md). On this development Mac the Xcode selection is
`export DEVELOPER_DIR=/Applications/Xcode-27.2.0.app/Contents/Developer`.

```sh
./chimera/chimera validate ../lingomage --platform ios
./chimera/chimera build ../lingomage --platform ios
./chimera/chimera build ../lingomage --platform ios --device --output chimera/out/device
./chimera/chimera build ../lingomage --platform ios --stage-only chimera/out/inspect
python3 -B -m unittest discover -s chimera/tests
(cd chimera-ios && LINGOMAGE_ROOT="$PWD/../../lingomage" swift test)
scripts/check-ios.sh   # all non-interactive checks in one run
```

Each regeneration replaces the generated project. Keep edits in the source templates. Use
separate output directories for builds you want to keep. Without a signing team the device
build verifies compilation only. Run these UI tests on a clean English-language simulator
after stopping other virtual devices. Substitute an installed simulator name as needed.

```sh
cd chimera/out/com.wynh.lingomage/ios
xcodebuild -scheme Chimera -destination 'platform=iOS Simulator,name=iPhone 18 Pro' \
  -derivedDataPath DerivedData -parallel-testing-enabled NO test CODE_SIGNING_ALLOWED=NO
```

`testLingoMagePhotoImportReadsOnDevice` imports a photographed page through the photo picker and
on-device text recognition. It needs that page in the simulator's photo library and runs only when
asked:

```sh
xcrun simctl addmedia booted StandaloneUITests/photo-import-page.jpg
TEST_RUNNER_PHOTO_IMPORT=1 xcodebuild -scheme Chimera -destination 'platform=iOS Simulator,name=iPhone 18 Pro' \
  -derivedDataPath DerivedData -parallel-testing-enabled NO test CODE_SIGNING_ALLOWED=NO \
  -only-testing:ChimeraUITests/StandaloneUITests/testLingoMagePhotoImportReadsOnDevice
```

## Runtime and data

The CLI stages declared files and initializes mutable seed files from manifest defaults.
The generated target uses SwiftUI, WKWebView and a per-app sandbox. It excludes library,
editor, GitHub installation, App Intents and executable ZIP imports. A changed payload
rebuilds the workspace in a staging directory. Existing data files survive replacement and
the host recovers an interrupted directory swap on launch. The bridge permits writes to
unprotected JSON, text, JPEG, PNG, WebP, MP3, M4A and WAV files. Managed resources are
protected. The bridge reports no disk capacity.

## Settings

The host has no settings screen or button: the subapp draws settings over the `AppSettings` and
`AppAI` bridges. The host shows only system pickers, the system notification settings, the AI
key prompt. `openProvider` and `openBackup` reply `unavailable`, and
there is no `ai.openSettings`. With `ui.settingsEntry: "integrated"` (default) the app icon has a
**Settings** quick action that sends the page `app2:open-settings`; `none` omits it.

A data backup is a plain JSON envelope containing the app ID, format version and the
manifest's JSON seed files. A restore requires the same app ID, known seed paths and
matching top-level JSON types. It replaces only the included files after the page has asked the user.
It excludes credentials, native preferences, permissions, attachments and application code.
This format is separate from App² workspace archives. Use LingoMage story export/import
for Android transfers. Test both directions before release.

The AI channel is available only for declared, supported providers. OpenRouter and custom
HTTPS Chat Completions endpoints use device-only Keychain credentials. The host checks the OpenRouter key or requests the custom
endpoint’s model list to verify the chosen connection. Adding a service is the user's
consent to send it content, so there is no separate prompt; turning the service off or removing
it withdraws that consent and stops its unfinished requests. The host adds no request rate limit.
ChatGPT sign-in is available. Requests
return complete responses. Background time is limited. The active process retains an expiration
error for a resumed page. Process termination discards the native request ledger.

`window.AppTextRecognition` reads printed text in photos with Apple's Vision framework, on the
device and without network or consent, as App²'s starter `PACKAGING.md` specifies under
"On-device text recognition". Android App² has no equivalent. The channel validates images like
AI images (JPEG, PNG or WebP, at most 5 MiB), detects the language unless the subapp gives hints,
and returns raw lines with confidences and top-left boxes; joining them is the subapp's job.

## Release checklist

- Build from a clean App² checkout at the tested commit and record that commit with the release.
- Test on a physical iPhone with a clean install and over a prior build containing stories.
  Check safe areas, keyboard, VoiceOver, Japanese ruby, selection, translation, speech and
  interruptions. Check notification denial and revocation in iOS Settings, offline reading and data restore.
- With authorized test accounts, verify provider connection, removing and turning off a service, generation,
  cancellation, network loss and foreground recovery. Test free and paid limits separately.
- Review vocabulary licensing before distribution. LingoMage 1.19.0 and earlier package word lists for
  non-commercial use only. Later versions (from LingoMage commit `7e5e7c08`) package only lists that allow
  commercial use, with credit to the sources and changed lists under the same license. Check the
  [License section](https://github.com/javiercmh/lingomage#license) of the version you package.
- Review the [privacy policy](https://github.com/javiercmh/lingomage/blob/main/PRIVACY.md) against the final
  providers and check that it is published before submission.
- Confirm the bundle ID and team, install signing credentials, and use a unique build number.
  From the App² repository root, with CHIMERA_IOS_DEVELOPMENT_TEAM set, run the following command.

```sh
CHIMERA_IOS_BUILD_NUMBER=2 ./chimera/chimera build ../lingomage --platform ios --archive
```

Inspect the archive in Xcode Organizer, validate it, and obtain release approval before
uploading. Prepare screenshots on the target devices, a support URL, privacy disclosures,
age rating and a working reviewer path. Verify the TestFlight build before App Review.
