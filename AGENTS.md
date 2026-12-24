# AGENTS.md — Developer & AI Agent Guidelines

This document provides architectural context, coding standards, and operational guidelines for AI agents and developers working on the **AppApp (App²)** codebase.

---

## 1. Codebase Summary & Architecture

**AppApp** (stylized as **App²**) is an Android application written in **Kotlin** that allows dynamic runtime creation, editing, and execution of modular web applications (`index.html`, `style.css`, `app.js`, `manifest.json`, and custom data files) inside a hardware-accelerated Android `WebView`, while providing direct platform access via a JavaScript bridge (`window.AndroidStorage`, also aliased as `window.AndroidMemory` and `window.AndroidNotification`).

Keep device integration in the shared runtime used by App² and chimeras. App² Stable and Dev correspond to their subapps’ stable and development tracks. Route permission requests to the OS and preserve workspace and origin isolation. See the [vision plan](docs/VISION_PLAN.md) for the rollout.

### Core Modules & Packages

| Package / File | Purpose |
| :--- | :--- |
| `com.wynh.appapp.SubappLibraryActivity` | Launcher library for opening, editing, installing, importing, and deleting saved subapps. |
| `com.wynh.appapp.MainActivity` | Editor whose tools and WebView remain bound to one subapp ID. |
| `com.wynh.appapp.SubappRuntimeActivity` | Standalone document task launched by each subapp shortcut. Handles rotation and size changes itself, so the page is resized rather than reloaded and keeps its history and AI session. |
| `com.wynh.appapp.editor.SyntaxHighlighter` | Fast regex-based syntax highlighter for HTML, CSS, JavaScript, and JSON code in `EditText`. |
| `com.wynh.appapp.editor.SearchHelper` | In-file text search and match navigation helper for `EditText`. |
| `com.wynh.appapp.workspace.SubappRepository` | Owns stable app IDs and migrates the former single workspace into the library. |
| `com.wynh.appapp.workspace.WorkspaceManager` | Manages one app workspace under `filesDir/subapps/<id>/workspace/`. |
| `com.wynh.appapp.workspace.WorkspaceHistoryManager` | Manages snapshots in that app's `workspace_history.json`. |
| `com.wynh.appapp.workspace.WorkspacePackageManager` | Handles selective ZIP export/packaging, Android Sharesheet integration, direct stream export, and secure ZIP extraction with Zip-Slip defense and auto-backup snapshots. |
| `com.wynh.appapp.bridge.NativeStorageBridge` | Native implementation behind `window.AndroidStorage`, `window.AndroidMemory`, and `window.AndroidNotification` (its `jsMethods` table is the whole JavaScript surface). Manages persistent key-value state, unified file I/O directly in `workspace/`, native system notifications, and `AlarmManager`-backed scheduled notifications. |
| `com.wynh.appapp.ai` | App-owned AI provider settings, encrypted ChatGPT credentials and OpenRouter API key, native model/inference requests, background request service and the origin-restricted asynchronous web message API. Each subapp has its own services and storage; the services App² shared between apps before 1.17.0 (prefs `appapp_ai`, `appapp-*.enc`) move once into the installed LingoMage at start-up (`LegacyAiServices`, called from `AppAiApplication.onCreate`), and nothing else may read or write that shared storage. Chimera keeps using it as its single app's storage (`RuntimeHost.fixedAppId`). |
| `com.wynh.appapp.share` | Origin-restricted `window.AppShare` channel for Android Sharesheet text and UTF-8 file sharing: bounded off-UI-thread message parsing, temporary `cacheDir/shares/` files behind the FileProvider, and activity-owned chooser exclusion that survives rotation. |
| `com.wynh.appapp.saveas` / `channel` | Origin-restricted `window.AppSave` channel, built on `channel/ChannelProcessor` (bounded parsing, foreground and reservation guards, stale-page reply suppression) and `DocumentGuard` (generation and reservation checked under the workspace lock). Save as: staged snapshot in `cacheDir/saveas`, the Android create-document picker, and an application-scope write; `saved` is reported only after the write succeeded. Opening a file from the phone needs no host channel: a subapp uses a standard `<input type="file">`, served by `RuntimeFileChooser` (see the starter `PACKAGING.md`). Sizes, limits and lifecycle guarantees are in the starter `PACKAGING.md`. No capability grant is stored: the picker is the user's decision. |
| `com.wynh.appapp.bridge.TokenGatedBridge` | The only `@JavascriptInterface` object: one `call(token, method, argsJson)` method that rejects calls without the per-WebView secret and validates arguments against `jsMethods`. Also builds the document-start shim. |
| `com.wynh.appapp.SelectionAwareWebView` | The WebView for editor and runtime. Empties Android's floating selection menu when the page asks (`setSelectionMenuSuppressed`), and ignores window-focus loss while the soft keyboard is visible: Gboard's language picker (spacebar hold) is an IME dialog that takes window focus, and the WebView would otherwise hide the keyboard and close the picker with it. Focus gain is still forwarded. |
| `com.wynh.appapp.runtime.SubappWebViews` / `SubappWebViewClient` | Shared hardened WebView setup for editor and runtime: settings, origin-only bridge installation, navigation policy, workspace asset serving and static 404s. |
| `com.wynh.appapp.bridge.ScheduledNotificationReceiver` | Posts a notification armed earlier via `scheduleNotification`. Runs even when the app process is cold, so it re-creates the notification channel itself. |
| `com.wynh.appapp.bridge.AlarmBootReceiver` | Re-arms persisted scheduled notifications after `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`, which clear pending alarms. |
| `com.wynh.appapp.templates.DefaultWebApp` | Loads the starter template files dynamically from standalone assets (`app/src/main/assets/starter_template/`). |

**Modules.** `:runtime` (Android library, `runtime/`) holds the subapp runtime: `bridge`, `workspace`, `runtime`, `channel`, `share`, `saveas`, `speech`, `translation`, `ai`, `updates`, `settings`, `templates` and `host`. `:app` (`app/`) holds App²'s screens and identity: `SubappLibraryActivity`, `MainActivity`, `SubappRuntimeActivity`, `editor`, the library, backup and update-review controllers, `AiSettingsController` and the `Application`, which implements `host.RuntimeHost`. Runtime code must not reference `:app` classes or App²'s `BuildConfig`; add what it needs to `RuntimeHost` instead. Runtime unit tests and their fixtures are in `runtime/src/test`; device tests stay in `app/src/androidTest` because they drive App²'s activities, and test hooks they use are public with `@VisibleForTesting`. Runtime strings and layouts live in `runtime/src/main/res` and are referenced as `com.wynh.appapp.runtime.R`.

The Kotlin namespace is `com.wynh.appapp`. The production installed application ID is `com.wynh.appapp`; the separate Dev variant uses `com.wynh.appapp.dev`. Keep source declarations and ProGuard rules in the Kotlin namespace. Use the actual installed application ID for ADB package commands such as `pm path`, `run-as`, `force-stop`, and `monkey`. Dev shortcut links use `appapp-dev`; production uses `appapp`. See [Dev distribution and signing](docs/DEV_DISTRIBUTION.md).

---

All documentation is indexed in [docs/README.md](docs/README.md). Current ownership and transaction rules: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

### Chimera builder and iOS host

`chimera/` is the Python builder (CLI, `schema/`, `tests/`), `chimera-android/` the Android shell module and `chimera-ios/` the iOS host (Swift package `AppAppKit`, the standalone target and the library prototype). All three build from this one checkout: no submodule and no pinned App² version. The separate `chimera` repository is retired. Guides: [CHIMERA_ANDROID.md](docs/CHIMERA_ANDROID.md) and [CHIMERA_IOS.md](docs/CHIMERA_IOS.md).

- Keep the standalone iOS app and the library prototype building. Only the standalone target may ship; keep the editor, library and executable import flows out of it.
- Build iOS with Xcode's toolchain (for example `DEVELOPER_DIR=/Applications/Xcode-27.2.0.app/Contents/Developer`). `swift test` in `chimera-ios/` runs the core and real-WebKit runtime tests on macOS. Run `xcodegen generate` after changing `chimera-ios/project.yml` or adding files; the generated `AppApp.xcodeproj` is not committed. `scripts/check-ios.sh` runs the non-interactive iOS checks.
- Run only one virtual device at a time on the development Mac (Android emulator or iOS Simulator); shut one down before booting the other.

## 2. Workspace & Unified Directory Architecture

Each saved app has an isolated internal directory:
```
filesDir/subapps/<id>/
├── workspace/
│   ├── index.html   # Primary HTML entrypoint & UI layout
│   ├── manifest.json# App metadata & identity configuration
│   ├── data/        # App data and settings
│   ├── css/         # Stylesheets
│   ├── js/          # App modules and bridge wrapper
│   ├── icon.png     # Optional app icon
│   └── app.log      # Runtime console, error & bridge logs
└── workspace_history.json
```
Stable IDs are stored in `filesDir/subapps/index.json`. Runtime pages use
`https://<id>.app.local/`, isolating WebView origin storage. Bridge state and alarms are scoped to
the same ID. Shortcuts and Recent Apps document tasks carry that ID, so renaming an app does not
change its identity. On first launch, a verified migration moves the former single workspace into
the library.

The starter template ships its own `AGENTS.md` (how to build an app for App²) and `PACKAGING.md` (the runtime contract from the web app's point of view: bridge API, platform limits, packaging rules; see section 8). **When the JavaScript bridge changes, update `PACKAGING.md`, and the starter `AGENTS.md` only where its guidance changes.**

The library’s Settings → AI section manages shared AI provider setup (`chatgpt`, `openrouter`, `gemini`, `claude`, and custom endpoints), while each running subapp also exposes integrated host settings via `window.AppSettings` (`SettingsWebMessageBridge`) and `window.AppUpdates` (`UpdateWebMessageBridge`). Subapps can
use the origin-limited `window.AppAI` asynchronous channel through `js/bridge.js`; credentials and
request headers remain native and are never written into a subapp workspace.

The starter wrapper exports `ai.providers()`, `ai.models(providerId)`, `ai.start({ providerId, model,
instructions, input, reasoningEffort, images })` (optional photos, validated natively; `ai.imagesSupported()` reports host support), `ai.result(id)`, `ai.wait(id)`, `ai.cancel(id)` and
`ai.acknowledge(id)`, `ai.settingsSupported()` / `ai.openSettings()`, `hostSettings` (`status`, `syncTheme`,
`exportData`, `chooseRestore`, `applyRestore`, `openProvider`, `openNotifications`, `openBackup`, `openPermissions`), and `updates` (`available`, `status`, `open`). Every subapp draws its own settings over these bridges. iOS has no host settings screens (`openProvider`, `openBackup` and `ai.openSettings` are Android only); on either platform a chimera has no settings button, only the Settings shortcut on its icon. Focused native host dialogs dispatch `app2:settings`, `chimera:settings`, `app2:notifperm`, `app2:alarmperm`, and `app2:updates` on close. Native inference
uses ChatGPT Responses streaming, Gemini, Claude, OpenRouter, or OpenAI-compatible custom endpoints and returns text only after a completed response. Results remain
available for retrying a subapp save until acknowledgement or task closure.

### File-Based Persistence Standard (JSON in `data/`)
All application data, domain entities, and user settings **must be stored in plain files inside the `data/` folder** (such as `data/entries.json` and `data/settings.json`). Do not rely on opaque host `SharedPreferences` (`saveState`/`loadState`) for domain configuration. File-based storage guarantees that:
- Data and settings are directly inspectable and editable inside the App Editor Hub (`</>`).
- Data is bundled into ZIP archives when using the Import/Export feature or Android Sharesheet.
- Data is versioned and safely rolled back during workspace snapshot restores.
- Data works seamlessly with the standalone local `dev_server.py`.

### Asset Interception
Each app's `WebView` loads `https://<id>.app.local/index.html`. Requests for that exact app host (e.g. `<link rel="stylesheet" href="style.css">`, `<script src="app.js"></script>`, or JSON/image assets) are intercepted in `WebViewClient.shouldInterceptRequest` and served from that app's `filesDir/subapps/<id>/workspace/` with auto-resolved MIME types.

---

## 3. Android UI & Edge-to-Edge Guidelines

1. **Edge-to-Edge & WindowInsets**:
   - `enableEdgeToEdge()` is called in `MainActivity.onCreate()`.
   - Use `ViewCompat.setOnApplyWindowInsetsListener` to dynamically pad status bar / notch / display cutout insets (`systemBars() | displayCutout()`) on top bars, and navigation bar / soft keyboard (`WindowInsetsCompat.Type.ime()`) on bottom containers.
   - Do **not** hardcode top status bar margins or fixed heights.
   - The runtime `WebView` is rendered edge-to-edge with zero native view padding, so the inner web application owns all of its own padding and layout.
2. **Web Safe Areas** — two sources, combined:
   - Android `WebView` derives `env(safe-area-inset-*)` from the **display cutout only**. It never reports the status or navigation bars, so `env(safe-area-inset-bottom)` is `0px` on a gesture-nav phone.
   - `MainActivity.pushInsetsToWebView()` therefore publishes the real `systemBars() | displayCutout()` insets onto `document.documentElement` as `--app-inset-top`, `--app-inset-right`, `--app-inset-bottom` and `--app-inset-left` (CSS px), and fires an `app2:insets` event whose `detail.imeVisible` reports whether Android's on-screen keyboard is visible. The IME inset is not included in the safe-area variables. The top value is `0` while the App² toolbar is visible, because the toolbar already consumes it, and the full status bar inset in standalone mode.
   - Web stylesheets must combine both: `max(env(safe-area-inset-bottom, 0px), var(--app-inset-bottom, 0px))`. See the `--sa-*` tokens in the starter template's `css/style.css`.
   - Set `viewport-fit=cover` in the `<meta name="viewport">` tag, or `env()` stays zero.
3. **Editor Responsiveness & Flow**:
   - Dialog toolbars must remain horizontally scrollable (`HorizontalScrollView`) to accommodate narrow screens.
   - When closing the single-file editor with unsaved changes, prompt the user for confirmation.
4. **Library & Settings UI Guidelines**:
   - **One library list, no store**: The library is a single list with the toolbar (`App²` brand, `↻` refresh/update, `+ Import` tonal pill, `⚙` Settings). Do not add an app catalog or store surface.
   - **Unified Refresh & Non-Intrusive Update Feedback**: The top-bar `↻` spins in place while checking App² and installed subapps in parallel. Do not pop up a modal dialog on every check: show a compact dismissible top banner when a newer App² release is found (its **Review** opens the `HostUpdateSheet` with what's new and the download), light up card update chips/buttons plus a snackbar with **Review** when subapp updates are found, and show a brief snackbar when everything is up to date. An update chip opens that app's `SubappUpdateSheet` at once, with no progress dialog before it and one action; installing shows progress on the card, not in a modal. Warnings are never hidden under Details, and **Update all** never installs an update that has any. Keep the explicit `Check updates` modal dialog in **Settings → About**.
   - **Single-Step Import**: Use the top-bar `+ Import` pill to open one Import bottom sheet covering ZIP import, public GitHub repo/folder import, and starting from the Starter Demo template.
   - **Quiet Reorder Hint**: On **Your apps**, show the drag-to-reorder hint (`Long press an app to reorder`) as a subtle list footer only when 2 or more apps are installed — never as header subtext.
   - **Grouped Settings**: Keep library management, backups, history retention and App² update controls in the library. Subapp runtime dialogs follow the shared DayNight theme through `hostSettings.syncTheme`. Use the system notification settings and exact-alarm screens for device permissions. Data-only backup, provider setup and update review retain the embedding app's theme.
   - **Update status and switches**: An app's up-to-date result is the `sheet_update_status` bottom sheet (icon, name, status, version and check time, then the source with **Change**, automatic checks, Done). App² fixes the track to `main`; App² Dev defaults to `dev` and allows any branch. Add no Stable/Dev switch. Keep its wording in step with Chimera's update sheet. Every `MaterialSwitch` uses `Widget.AppApp.Switch` from the themes, whose off state keeps at least 3:1 contrast (WCAG 1.4.11); do not tint switches per layout.

---

## 4. Development & Tooling Standards

1. **Language & JDK**:
   - **Kotlin** with JVM target `17`.
   - Compatible with **JDK 17** or **JDK 21**. Do **not** configure Gradle to use JDK 23+ or 25 directly without updating Gradle wrapper.
   - On the current macOS host use JDK 21 at `/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`
     (`env JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew …`). Android Studio's
     bundled JBR is JDK 25 and is unsupported here; do not point Gradle at it.
2. **Build System**:
   - **Gradle Kotlin DSL** (`*.gradle.kts`).
   - Root project name: `"AppApp"`.
   - Dependency versions must be defined in `gradle/libs.versions.toml` (Gradle Version Catalog).
   - Release signing reads `APPAPP_RELEASE_STORE_FILE`, `APPAPP_RELEASE_STORE_PASSWORD`,
     `APPAPP_RELEASE_KEY_ALIAS`, and `APPAPP_RELEASE_KEY_PASSWORD` from Gradle properties.
     Keep these values and the keystore outside the repository (for example, in
     `~/.gradle/gradle.properties`); never commit signing secrets or keystore files.
     Build a signed APK with `./gradlew :app:assembleSignedRelease`, which refuses to run without
     these properties; the output is
     `app/build/outputs/apk/release/app-release.apk`.
   - To update an existing installation, the release APK must be signed with the same key as
     that installation. The current AppApp phone installation uses SHA-256 certificate
     fingerprint `d3a30c1acecc9008f11711c39013353f00fc58b540a26eba95bb3556eb02e89a`.
     Verify an APK with `apksigner verify --print-certs <apk>` before installing. A newly
     generated key cannot update an installation signed by the previous key; do not uninstall
     the app to work around a signing mismatch.
3. **Android Target / Min SDK**:
   - `compileSdk = 37`, `targetSdk = 37`, `minSdk = 26` (see the current Gradle configuration).
4. **Android UI Framework**:
   - Material Design 3 components.
   - **ViewBinding** enabled (`buildFeatures { viewBinding = true }`).
5. **Version Control**:
   - Commit or push only when asked. Day-to-day work goes to the long-lived `dev` branch; `main` only
     moves for a release, by fast-forwarding it to `dev` (no merge commits). To release, commit the
     release on `dev`, push `dev`, then push that same commit to `main` (`git push origin dev:main`).
     Pushing to `main` is expected; creating commits that exist only on `main` is not. Dev builds
     are labelled `<versionName>-dev.<N>` from `dev`, so a release commit made on `main` would
     leave Dev showing an older version than production. Both workflows refuse to build when
     `main` has commits `dev` lacks.
   - Do **not** create other branches for the work unless the request explicitly asks for one.
   - Do not push with failing tests. Fix the implementation or the test, then verify the complete required suite passes on the final changes. A passing isolated retry does not override a failed full run. Inspect test reports as well as the Gradle exit status; report missing prerequisites and skips explicitly.
   - Before pushing a native change, run `./gradlew :runtime:testDebugUnitTest :app:testDebugUnitTest` and the instrumented
     tests (`./gradlew :app:connectedDebugAndroidTest` on the `Medium_Phone` emulator with
     animations off, or without uninstalling App², see the emulator section). GitHub Checks then cover the release and Dev
     builds and the rest on every branch.
   - Lint runs before the push, not only in CI: enable the tracked hook once per clone with
     `git config core.hooksPath .githooks`. `.githooks/pre-push` runs `:runtime:lintDebug :app:lintDebug` when the pushed
     commits change the Android build. It lints the checked-out files, so push the commit you have checked out. Do not
     bypass it with `--no-verify` to get a lint error past it.
   - Keep commits focused: split unrelated fixes into separate commits rather than one omnibus change.
6. **Releasing**:
   - Only on the user's request. On `dev`, bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts`.
     `versionName` is semantic: **minor** for a new feature, **patch** for fixes or polish only,
     **major** only for a change that breaks installed subapps, the bridge contract or stored data;
     removing or reworking a rarely used option is not major.
   - Releases go to GitHub only: F-Droid is paused until the owner finishes its requirements, so
     add no `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` and skip F-Droid steps
     until told otherwise. Commit `Release AppApp x.y.z` and tag `vx.y.z`. Never move or force-push
     an existing tag; ship a patch version instead.
   - Build `:app:assembleSignedRelease`, verify the certificate fingerprint above, and copy the APK to
     `AppApp-x.y.z.apk` with `AppApp-x.y.z.apk.sha256` (`sha256sum` output). Installed apps download
     exactly that file name to update themselves, so never rename it.
   - Once F-Droid resumes, it verifies that APK against its own unsigned rebuild (`docs/FDROID.md`). Build it with
     Eclipse Temurin 21, as the production workflow does: a JDK whose zlib is zlib-ng (for example
     a JBR using Fedora's system zlib) writes different `assets/dexopt/baseline.prof*` bytes.
   - Publish a GitHub release for the tag with both files, marked latest, titled
     `App² x.y.z — Short description`. The release body is the changelog: what users get, in
     topical `##` sections (new features, fixes, anything they must do), then Installation. Leave out
     internal work and test or verification details; the CI run records those. The update sheet
     shows everything except the Installation section. GitHub Releases are
     the only full changelog; there is no changelog file in the repository. Pushing a tag alone does
     not create a release.
   - Use `gh` (installed in `~/.local/bin`, logged in as the owner). If it is missing or logged
     out, ask the user to install or authenticate it.

---

## 5. Extending the JavaScript Bridge

**App² provides, subapps draw.** App² provides native functionality through the bridge; the subapp draws the interface and calls that functionality. Ship a new host feature as bridge calls that return typed results and error codes (never host-written prose for the page to show), not as a host screen. Subapps draw every screen, including API key entry (`ai.services.saveKey`), the update review and install progress (`updates.review`, `install`, `hostReview`, `installHost`) and device permission status. The native screens left are Android's own (permission prompts, the package installer, file pickers), the ChatGPT browser sign-in, and the workspace cover and stopped-app dialog of the runtime. Host strings therefore need no translations. Existing host screens (`openBackup`, `openNotifications`, `openPermissions`, `openProvider`, `ai.services.connect`, `updates.open`) stay as fallbacks for subapps that do not draw their own.

**Android Back.** The host sends Back through the page's History API and closes the app when no entry is left. A subapp with more than one screen returns to its main screen before a further Back closes it: it keeps one history entry while it is away from that screen. Dialogs close first. The entry must be pushed after the page has loaded, because the host counts `pushState` calls from then on.

### How the bridge is exposed

`addJavascriptInterface` injects an object into **every** frame, including cross-origin and opaque
sandboxed iframes, so no capability may be registered with it directly. Instead
`SubappWebViews.installStorageBridge` (used by both `MainActivity` and `SubappRuntimeActivity`):

- registers one `TokenGatedBridge` as `__app2NativeBridge`, holding a per-WebView 256-bit
  `SecureRandom` token. Calls with a wrong or missing token are rejected (constant-time compare)
  before any argument is parsed or any method runs;
- adds a `WebViewCompat.addDocumentStartJavaScript` shim limited to `https://<id>.app.local`. It
  keeps the token and raw object in a closure, deletes `window.__app2NativeBridge`, and defines
  `window.AndroidStorage`, `AndroidMemory` and `AndroidNotification` as one frozen object whose
  synchronous methods keep the historical names, argument counts and return values, so existing
  workspaces' `bridge.js` work unchanged;
- fails closed: without `WebViewFeature.DOCUMENT_START_SCRIPT` the bridge is not exposed and an
  error is logged;
- sends calls of methods whose parameters are all strings through `callText`, which takes the
  strings as they are and returns a tagged string instead of JSON, so large file bodies are not
  stringified, escaped and parsed again (this halved 15 MB writes and reads). Other calls, and
  calls with non-string arguments (which keep their coercion), use the JSON `call`;
- carries `writeFileAsync` bodies as UTF-8 bytes in an ArrayBuffer over the origin-limited
  `AsyncFileChannel` WebMessage listener (`__app2Files`), queued per workspace in
  `AsyncWriteQueue`. Synchronous file calls wait for that queue, and while a document has
  asynchronous writes in flight the shim first calls the internal `__awaitAsyncWrites`, so no later
  call overtakes an earlier write. `jsMethods` names starting with `_` are internal to the shim.

Bridge methods log routine `[Storage] …` lines and `[… Error]`/`[… Warning]` lines; the runtime
forwards only the latter to `app.log` (`NativeStorageBridge.isProblemLine`), so refusal reasons are
visible without a log write on every save.

Same-origin frames of the app also receive the shim (accepted: they are the app's own code).
Frames of other origins and external pages get no token, so they can neither read nor write.
`SubappWebViewClient` keeps the main frame on the app origin: a gesture `http(s)`/`mailto:`/`tel:`
link opens externally via `ACTION_VIEW`, every other off-origin main-frame navigation (including
redirects) is dropped, and a foreign document that commits anyway (e.g. a form POST, which skips
`shouldOverrideUrlLoading`) triggers a reload of the app entry. File/content URL access and mixed
content are disabled. Missing workspace files return a static 404 page; the path is logged only.

When adding new bridge methods for the runtime web app:

1. Add the method in `NativeStorageBridge.kt` (or a specialized bridge class) and an entry in its
   `jsMethods` table with the parameter types (`ArgType.STRING`, `INT` or `BOOLEAN`). Do **not**
   annotate it with `@JavascriptInterface` or register it with `addJavascriptInterface`.
2. Keep return types primitive (`String`, `Boolean`, `Int`) or JSON-encoded strings for complex objects.
3. Ensure methods run safely and handle exceptions gracefully; an exception becomes a JS `Error`.
4. Asynchronous or main-frame-only capabilities should use an origin-restricted
   `WebViewCompat.addWebMessageListener` channel instead (see `ai`, `speech`, `translation`, `share`, `save`).
5. Document the change in the starter `PACKAGING.md` and mirror it in the template's `bridge.js`.

### OS permissions and network policy

Use Android's permission and special-access APIs for notifications and exact alarms. The bridge
reports OS state. AI and Internet use the configured provider and the host's network access.
Keep WebView navigation, workspace isolation and local host and cleartext filtering separate from
permissions. Document new bridge calls in the starter `PACKAGING.md` and user data flows in `PRIVACY.md`.

### Current bridge surface

`NativeStorageBridge` exposes key-value state (`saveState` / `loadState` / `removeState` /
`clearAllState`), file I/O (`writeFile` / `writeFileAsync` / `readFile` / `appendFile` / `fileExists` /
`deleteFile` / `listFiles`),
**binary file I/O (`writeFileBase64` / `readFileBase64`)**, telemetry (`getStorageStats`), and
notifications (`showNotification` / `showNotificationWithId` / `cancelNotification` /
`hasNotificationPermission` / `requestNotificationPermission` / `openNotificationSettings`), and **scheduled notifications
(`scheduleNotification` / `cancelScheduledNotification` / `canScheduleInexactNotifications` / `canScheduleExactNotifications` /
`requestExactNotificationPermission`)**.

`setSelectionMenuSuppressed(Boolean)` hides Android's floating text-selection menu for the current
page load (handles and selection events remain). Only action modes that contain the standard selection items (copy, cut, paste, select all, share) are emptied; other native menus are left alone. `RuntimeSession` resets it in `onPageStarted` for both activities.

`openNotificationSettings()` opens this app's notification screen (falling back to the app details
page). It is the only route left for a user on API 26-32, where no runtime prompt exists, or one who
has already refused the prompt — Android then silently declines to show it again. App²'s own Settings
dialog exposes the same thing in its **Notifications** card.

Scheduled notifications use `AlarmManager`, so they fire with the app closed: exactly while the app holds
exact-alarm access, approximately otherwise. A subapp that needs precision asks for the access; the host never
requires it. `ScheduledNotificationReceiver` posts them (it re-creates the notification channel, since the
alarm can wake a cold process) and `AlarmBootReceiver` re-arms the persisted list after a reboot, app update or
access grant. `SCHEDULE_EXACT_ALARM` is declared by `:app`, not `:runtime`: a chimera declares exact access only
through `android.exactAlarms` in its `chimera.json`. API 26-30 schedule exactly without it. Android may throttle
alarms while the device is idle, and force-stopping the app prevents delivery until it is opened again.

`SubappNotificationStyle` gives every subapp notification its monochrome manifest icon, and in a library host
its name (no large icon, which crowds the row); use it for any new notification. Post a subapp's one-off and scheduled notifications through
its `post`, which keeps each subapp in its own group; Android otherwise bundles them under App².

`WebChromeClient.onShowFileChooser` is implemented by the shared `RuntimeSession` and `RuntimeFileChooser`, so `<input type="file">` works
inside the runtime web app. Pair it with `writeFileBase64` to persist a picked image as a real
binary file that the current subapp's origin interceptor can then serve via `<img src="...">`.

---

## 6. Testing & Verification

- **Verify now, don't defer.** Check behaviour with automated tests or on the emulator as part of the change. Do not keep lists of pending manual checks; what remains untested is reported by users.
- **Keep host tests self-contained.** App² tests must use the bundled Starter Demo or disposable test subapps defined in this repository, with fake providers where appropriate. Do not require downloaded third-party apps, external ZIP fixtures or personal installations. App-specific integration tests belong in the subapp’s repository.
- **Test behavior, not incidental wording.** Locate UI controls by stable view IDs and assert visibility, enabled/selected state, touch-target/layout constraints, and the outcomes of interactions. Do not select actions or wait for screens using hard-coded titles, button labels, status sentences or version/progress text. Check queue order through the affected app IDs and installed versions.
- **Avoid copy snapshots and copy-only tests.** Changing user-facing prose must not require updating tests. Assert typed error codes, rejected operations, unchanged files/grants, cleanup, persistence and retry behavior instead of matching exception messages or rendered explanations. Do not replace sentence assertions with weak checks that text is nonempty, or generate expected prose using the same formatter under test. Remove tests whose only purpose is to freeze wording when behavior is covered elsewhere.
- **Exact values still matter for contracts.** Keep assertions for protocol fields, URLs, serialized data, file contents, generated model output, and secret/payload redaction. Fixture filenames and user-entered text are data, not UI copy. Use screenshot/layout inspection for visual changes; do not freeze pixel-perfect snapshots of an entire screen unless explicitly required.

- **Gradle Validation**: Use the checked-in Gradle Wrapper for CLI builds, or build/sync in Android Studio. First check `./gradlew --version` so the Gradle version and JVM are known; then run `./gradlew :app:assembleDebug`. Run `./gradlew test` or the relevant module task when JVM tests exist. Include `--warning-mode all` when diagnosing Gradle deprecations; fix the originating build logic/plugin rather than hiding warnings. Do not install or update Gradle outside the wrapper just to build this project.
- **Persistence Verification**: When modifying storage logic, test by adding items, terminating the process, and verifying that state reloads identically on restart.
- **History & Snapshots**: Known UTF-8 text only; default four recent snapshots plus one baseline. Verify that workspace snapshots are taken before "Run" and that snapshot restoration properly updates the editor and runtime.
- **Example App Device Tests**: Working Hours is maintained at https://github.com/javiercmh/working-hours; examples are linked in `README.md`. An installed App² subapp runs its own private workspace. Test changed app-owned files only in a separate disposable test subapp and compare source/device hashes before claiming coverage. Never overwrite `data/`, `app.log`, or other user files to test code.
- **Keyboard-Aware Bottom Bars**: Do not infer that the on-screen keyboard is open from input focus. On Android, use `app2:insets` event `detail.imeVisible`; a hardware keyboard can focus a text field while the IME remains hidden. For browser previews without the host event, compare the viewport height to its pre-keyboard baseline.

### Android emulator and device testing

- Check `adb devices -l` before starting or installing. Use `-s <serial>` on every ADB command whenever an emulator and an external device may both be connected. Confirm the selected serial is the intended target; never rely on whichever device ADB happens to choose.
- Emulator tests are the default for flows that create, edit, import, reset, delete, migrate, or otherwise mutate subapp data. The development host's Android SDK is at `~/Library/Android/sdk`; its emulator executable is `~/Library/Android/sdk/emulator/emulator` and is not on `PATH` (`adb` is in `platform-tools` there). The AVD is named `Medium_Phone`; `Medium_Phone_API_37.0` is an alias of the same AVD, so use `Medium_Phone` only. Its configured Android 36 system image is not installed; the AVD boots from the installed Android 37.0 image (arm64-v8a) selected with `-sysdir` below. Do not search for another SDK, install another system image or create another emulator.
- To start the AVD when it is not running, run this in a terminal and leave it open:
  ```sh
  ~/Library/Android/sdk/emulator/emulator -avd Medium_Phone -sysdir ~/Library/Android/sdk/system-images/android-37.0/google_apis_playstore/arm64-v8a -no-snapshot-load -no-snapshot-save -no-boot-anim -gpu swangle
  ```
  This is the one canonical command. Without `-sysdir` the AVD looks for its missing Android 36 image and fails to boot. `-gpu swangle` is required for a working renderer on this host. `-no-snapshot-load` requests a cold boot and `-no-snapshot-save` keeps the run from writing a snapshot, both preserving AVD data. Do not add `-wipe-data` for routine tests. The running emulator is API 37, not the Android 36 image named in older validation notes (those records stay as written).
- **Keep the apps on existing emulators.** You may use an emulator that already holds subapps, but never delete the apps inside. If a test needs to delete apps, create a separate environment for it. `connectedDebugAndroidTest` counts, because it uninstalls App² when it ends.
- **Device tests without uninstalling.** On an emulator that holds apps, install both APKs over the existing ones and run the suite with `am instrument`, in the main user:
  ```sh
  ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
  adb -s <serial> install -r -t app/build/outputs/apk/debug/app-debug.apk
  adb -s <serial> install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
  adb -s <serial> shell am instrument -w com.wynh.appapp.test/androidx.test.runner.AndroidJUnitRunner
  ```
  - `am instrument` exits with 0 even when tests fail: read the output for `OK (N tests)`.
  - Hash `files/subapps` (through `run-as`) before and after. The tests expect a fresh install and can leave an `index.damaged-*.json` fixture behind; remove only what the run added.
  - The screen must stay on and unlocked. The emulator reports that it is not charging, so "stay awake" has no effect: raise `screen_off_timeout` for the run and restore it afterwards.
  - Do not use a secondary Android user: the Save as tests read the main user's shared storage.
- Wait for the selected device to be in state `device`, and, for an emulator, wait for `adb -s <serial> shell getprop sys.boot_completed` to print `1`. If the target does not become ready, report that instead of claiming an app test ran. In the examples below, replace `<serial>` with the exact serial shown by `adb devices -l` and `<id>` with the selected test subapp ID.
- **External-device data protection is mandatory.** Treat a connected physical device as containing valuable user data. Use `Medium_Phone` for every test that creates, edits, imports, reorders, resets, deletes, migrates, or otherwise mutates subapp data. Physical-phone tests should be read-only launch/smoke checks by default. Before any phone update, record the exact ADB serial and model. Phone updates target only the existing AppApp installation in the main profile, user 0. Check that AppApp is already installed in that same user (`pm list packages --user <userId> com.wynh.appapp` and `pm path --user <userId> com.wynh.appapp`). Samsung Secure Folder is outside the work scope and has no AppApp data. Do not access, inspect, launch, install into, or modify Secure Folder, and do not enumerate profiles as part of routine phone checks. Never use another profile as a substitute for the main-profile installation. If the expected package is absent in the intended profile, or the profile cannot be identified, stop. Do not install a fresh copy into another profile as a substitute.
- **Phone control is user-gated by wireless debugging.** The owner keeps wireless debugging off and enables it only when they want agents to work on the phone. While the phone is connected over ADB, that is standing permission for agents to control its interface (`adb shell input`, `screencap`, `uiautomator dump`) in the main profile, user 0, to run the backup, install the verified release update, and perform the read-only checks described here. It does not relax any other rule in this section: Secure Folder and other profiles stay off limits, and never uninstall, clear data, or alter user subapps. If the phone is not connected, ask the owner to enable wireless debugging rather than working around it.
- Before a phone update or any phone test that could write app data, use library → Settings → Subapp backup → Back up all subapps. Prefer this single full-library ZIP over exporting apps individually. Copy it off the phone, verify ZIP integrity, and check `backup.json`: every listed app must have its `manifest.json` and user `data/` files, and every file must match its recorded size and SHA-256. Record the library's app names/count before updating. Full-library backup includes workspace files, data and binary assets, but excludes App² settings, history, native state, reminders, AI credentials and browser storage; restoration adds new copies instead of overwriting existing apps. Use individual exports only when the full-library backup flow is unavailable. A Google/Android device backup is not a verified backup of AppApp workspaces. If an export cannot be made and verified, run the mutating test on the emulator. Never use a user's app as a test fixture, import over an existing app, delete/recreate a phone subapp during cleanup, or alter personal records, order, history, notifications, alarms, or bridge state. A phone-specific mutation is allowed only in a clearly named separate disposable subapp with test-only data, and it must remain separate from existing apps.
- `adb install -r` retains app data only when package name, Android user/profile, and signing certificate all match; it does not prove that data exists in that profile or restore missing data. For phone updates, build the signed release APK and compare its `apksigner verify --print-certs` SHA-256 with the installed package's certificate before installing. Use the release signing key; do not install a debug APK to a phone unless its certificate is verified to match. If package/profile/certificate checks fail or installation reports a signing mismatch, stop and report it. Never use `adb uninstall`, `pm clear`, clear-storage UI, factory reset, or reinstall without `-r` on an external device. Never work around a mismatch by uninstalling.
- For routine phone updates, make and verify one full-library backup before installing, and record the library's app names/count. After installing, open the library and confirm the same apps are present. Do not create a second backup, compare before/after file hashes, or inspect data sentinels as a routine step. If the library is empty or apps are unexpectedly missing, stop and report the observed state; do not restore, import, delete, or recreate entries without the owner's instruction. Report the library check accurately; it does not verify every app's internal data.
- Confirm AppApp is installed before testing:
  ```sh
  adb -s <serial> shell pm path com.wynh.appapp
  ```
  Install a debug update with `adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk` only on an emulator. On a physical phone use the signed release APK and verify the certificate first. If replacement fails due to a signing mismatch, stop and report it—do not uninstall to work around it.
  For a release update on a device, use the matching signed APK:
  `adb -s <serial> install -r app/build/outputs/apk/release/app-release.apk`.
  Confirm its certificate matches the installed app first; `-r` preserves app data.
- For a web-app JavaScript/CSS/HTML change, the WebView reads the selected app's `filesDir/subapps/<id>/workspace/`, not the repository or APK assets directly. An initialized workspace can be stale, including after editing the starter template. On the emulator, sync only changed app-owned code/assets into a disposable test subapp's matching workspace path; do not sync over user data. Identify its `<id>` from the library/repository before copying. With a debuggable build, stage a file and copy it to that exact workspace path with `run-as`, then compare hashes:
  ```sh
  adb -s <serial> push path/to/changed-file /data/local/tmp/appapp-test-file
  adb -s <serial> shell run-as com.wynh.appapp cp /data/local/tmp/appapp-test-file files/subapps/<id>/workspace/path/to/changed-file
  sha256sum path/to/changed-file
  adb -s <serial> shell run-as com.wynh.appapp sha256sum files/subapps/<id>/workspace/path/to/changed-file
  ```
  Only use direct sync on an emulator or a dedicated test subapp on an external device; never copy to an unknown ID or a user's app. If `run-as` is unavailable, use the app's editor or rebuild/reinstall; do not work around the app sandbox. For native Android code or manifest changes, build and install the APK rather than copying files into a web workspace.
- After syncing, restart the app so the WebView reloads the files, then launch it on the explicitly selected serial:
  ```sh
  adb -s <serial> shell am force-stop com.wynh.appapp
  adb -s <serial> shell monkey -p com.wynh.appapp 1
  ```
  Verify the behavior in the UI. Use `adb -s <serial> exec-out screencap -p > /tmp/appapp-device.png` when a screenshot helps. Report the emulator/device model and exactly which controls and flows were exercised; do not claim an interaction was tested if the installed app does not expose it.

---

## 7. Common Gotchas & Environment Quirks

1. **Use the checked-in Gradle Wrapper**:
   - The repository includes `./gradlew`, `gradlew.bat`, and `gradle/wrapper/gradle-wrapper.jar`; the selected Gradle distribution is in `gradle/wrapper/gradle-wrapper.properties`.
   - Use `./gradlew` for CLI validation or Android Studio's configured Gradle integration. Do not hunt for or invoke a separate Gradle installation.
2. **Terminal Sandbox Isolation**:
   - The execution sandbox isolates filesystem access outside the workspace (`~/Library/Android/sdk` etc. cannot be probed from standard sandbox mode).
3. **Resource Binding CamelCase**:
   - XML view IDs like `btn_reset` or `btn_edit_code` map to ViewBinding properties `binding.btnReset` and `binding.btnEditCode`. When updating layouts, ensure all references in `MainActivity.kt` stay synchronized.
4. **MIME Resolution & Asset URLs**:
   - Each app's `https://<id>.app.local/` requests are intercepted from its own workspace. Ensure any new file types are registered in `WorkspaceManager.getMimeType()`.
5. **Workspace Files & Nested Subdirectories**:
   - `WorkspaceFiles`, `WorkspaceManager` and `NativeStorageBridge` support real nested subdirectories (e.g. `css/style.css`, `js/app.js`, `assets/images/photo.jpg`).
   - Slashes (`/`) are preserved for subdirectories, while path traversal (`..` escaping root) is strictly prevented. Parent directories are auto-created when writing files.
   - Bridge file calls go through `workspace/WorkspaceFiles.kt`; `BridgeWorkspaceFiles` adds bridge caps. The shared validator **rejects** unsafe paths
     (empty, `..`, backslash, control characters, over-long paths/segments) and keeps the
     historical `_` mapping for other non-`[A-Za-z0-9._-]` characters so existing files stay
     reachable. It refuses symbolic links anywhere below the workspace root, checks
     canonical containment on an exact path boundary, and enforces the caps in `BridgeFileLimits`
     (16 MiB text, 6 MiB binary, 64 KiB per `appendFile` call, 512 MiB per-workspace quota for
     bridge writes only). Editor, history, template and import writes are not subject to the quota.
     Keep the 16 MiB text cap: a larger file costs more on every synchronous save and read, and
     subapps are told to split growing data into one file per record instead.
   - The quota check uses `WorkspaceUsage`, a cached per-workspace total adjusted by each bridge
     write and delete. It is recounted exactly when the workspace generation changed, after any
     `WorkspaceOperations` lease or `WorkspaceManager` save, when older than 30 s, and whenever a
     write would bring it within 10% of the quota, so every refusal is decided by an exact count.
6. **Binary Files & History Snapshots**:
   - `WorkspaceHistoryManager` stores text versions as small indexes (`history/versions.json`,
     `history/initial.json`) that map paths to SHA-256 digests, and each distinct file content once
     as `history/blobs/<digest>`. Never load every version's contents to list or save versions
     (the former single-file format ran out of memory with a 15 MB data file). History restores
     text, so binary assets would be destroyed by a UTF-8 round-trip. Only known UTF-8 text extensions are captured and restored; unknown and binary files stay untouched, and so does a text-extension file that is not valid UTF-8 (for example a Windows-1252 CSV): capture skips it and restore neither deletes nor overwrites it. Consequence: **images are not version-controlled**,
     but a code rollback no longer corrupts `icon.png` or the user's photos. The former `workspace_history.json` and `workspace_initial_snapshot.json` are converted on first use. An unparseable index is renamed to `<name>.damaged-<time>.json` and a new list starts; never delete it, and blob cleanup pauses while one exists.
   - Destructive actions (delete, overwrite, restore, update, reset) still require their pre-action snapshot. Operations that replace code or data wholesale (restore, update, reset, delete) pass `replacement = true` to `WorkspaceOperations.reserve`/`WorkspaceActionController.execute`, which fences and reloads running pages; single-file saves, run snapshots, settings saves and backups do not.
7. **Starter Template Assets Are Read As Text**:
   - `DefaultWebApp.getStarterFile()` decodes assets as UTF-8, so **never** place a binary file in
     `assets/starter_template/` — it would be silently corrupted at install time.
8. **Bridge Signature Quirks** (all documented in the workspace `AGENTS.md` too):
   - `loadState(key, defaultValue)` has a Kotlin default argument but no `@JvmOverloads`, so
     JavaScript **must** pass both arguments.
   - `readFile` returns `""` for both "missing" and "empty" — pair with `fileExists`.
   - `showNotificationWithId` takes an `Int`; `Date.now()` overflows it. Prefer `showNotification`.
   - `scheduleNotification` takes the trigger time as a **`String`** of epoch milliseconds — a JS
     number arrives as a double and loses the value. Its `id` is an `Int`, same overflow caveat.
   - **Do not maintain legacy code unless explicitly stated otherwise.** Refactor cleanly and delete dead code rather than keeping migration shims.
9. **Kotlin Block Comments Nest — `/*` and `*/` Inside a Comment Will Break the Build**:
   - **Kotlin block comments nest**, unlike Java, C, or JavaScript. The lexer tracks depth, so a
     `/*` appearing *inside* a comment opens a **second** level, and the `*/` that looks like it
     closes the comment only unwinds one level. Everything after it is swallowed as comment —
     often to end of file.
   - This codebase is a minefield for it: the strings `https://app.local/*` and the MIME wildcard
     `*/*` appear constantly in prose, and both contain a comment delimiter.

     ```kotlin
     /**
      * Served by the `https://app.local/*` interceptor.   // ← opens a NESTED comment
      */                                                   // ← only closes the nested one
     fun stillInsideAComment() {}                          // silently not compiled
     ```

     The mirror-image case is a `*/` closing a comment **early**, which turns the remaining
     KDoc prose into code:

     ```kotlin
     /**
      * Falls back to */* when the types disagree.   // ← comment ends at the `*/`
      */                                             // ← now a syntax error
     ```
   - **Symptoms are misleading.** The nesting case reports no error at the comment. It reports
     `Unresolved reference` on members far below — including things the comment swallowed, like a
     `companion object` — so the reported line has nothing to do with the real cause. If you see a
     cluster of unresolved references in one file, check for a stray `/*` above them **first**.
   - **Rule**: never write a bare `/*` or `*/` inside a comment. Backticks and markdown do not help
     — the lexer does not know what markdown is. Reword instead: write `https://app.local`, or
     "a full wildcard" rather than `*/*`. Inside **string literals** these sequences are perfectly
     safe (`return "*/*"` is fine); the hazard is comments only.
   - **Do not verify by counting delimiters.** Comparing counts of `/*` and `*/` in a file produces
     false positives from string literals like `"*/*"` and false negatives from nesting, and a
     checker that only looks for early-closing comments cannot detect the nesting case at all.
     A correct check must lex the file: track nesting depth while skipping `//` line comments and
     `"`, `'`, and `"""` literals, then report any comment left unclosed at EOF and any `*/`
     encountered at depth 0.


## 8. Subapp-facing API and AI host notes

The web API that subapps use (bridge calls, permissions, AI, operation sessions, text to speech,
device translation, sharing, GitHub updates, browser development and workspace guarantees) is documented
once, in the starter template's [`PACKAGING.md`](app/src/main/assets/starter_template/PACKAGING.md),
which ships inside every new subapp. Its `AGENTS.md` links to it for app authors. Change that file
(and the template's `bridge.js`) when the bridge changes; do not copy its sections here.

Host-side AI details that subapps never see:

- Manage provider connections exclusively through **library → Settings → AI**. The AI card is collapsed by default and shows a one-line summary (connected services and what subapps see); expanding it lists only services the user has added, plus an **Add another service** menu for the rest. With nothing added, the header shows "+" and tapping it opens that menu directly. OpenRouter and the custom endpoint are verified inside their entry dialog: "Verify and save" keeps the dialog open, shows a failure on the field it concerns, and only a verified service is saved and listed. A saved service shows **Check connection** (re-verifies without generating text); replacing the key or editing the endpoint and removing it are in its overflow menu. Editing a custom endpoint may leave the key empty to keep the current key. **Available to subapps** appears only when there is a real choice (two or more connected, or the selected provider is not connected). Adding a service while the selected provider is disconnected selects the new service. ChatGPT uses OAuth; OpenRouter uses one native encrypted API key. A **custom endpoint** (any OpenAI-compatible service: base URL such as `https://host/v1` plus API key, using `/models` and `/chat/completions`) may have an optional user alias (up to 40 characters, shown as the card title, in Combined model labels and in the AI permission text; empty means "Custom endpoint"), is stored natively and encrypted, is verified by listing models, exposes provider ID `custom`, has no reasoning levels, and is billed by that service. Plain `http://` is accepted only when the host resolves exclusively to loopback, link-local or private addresses (RFC 1918, 100.64/10, IPv6 ULA), checked on save and on Check connection; otherwise HTTPS is required. The app's network security config permits cleartext for this reason only; subapp WebViews still refuse `http://` requests. Editors and subapps have no credential controls. **Available to subapps** exposes exactly one provider: `chatgpt`, `openrouter`, `custom`, or `combined` (App² AI). Combined is connected when at least one source is connected and lists ChatGPT models first, then OpenRouter models, with source labels. Model IDs are opaque, stable and unique within the exposed provider; do not parse them or hardcode model IDs. Explicit calls to hidden providers fail with `provider`.
- Each unfinished request has its own ongoing notification from `AiRequestService`, with **Open** and **Cancel** actions; Cancel affects only that request and stale actions are ignored. The service recomputes every notification, the single foreground one (promoted when it finishes) and its own stop from the request ledger (`reconcile`), so overlapping starts and finishes cannot leave stale notifications. The notification shows the app name derived natively from its manifest. `title` (60 characters) and `body` (140) are optional presentation text from the subapp: strings only (otherwise `invalid_request`), control characters removed, defaults "AI request in progress" / "AppApp will continue while you use another app.". They never reach the provider and are not stored in workspaces.
