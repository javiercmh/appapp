# Plan: App² as a thin layer between web apps and devices

## The direction

- **App² is a thin runtime layer.** It gives web apps (subapps) native capabilities on Android and iOS through one bridge contract. It is not an app store.
- **App² Stable runs stable subapps, App² Dev runs dev subapps.** There is no third "developer" App². Developers work in App² Dev, where several projects run side by side.
- **End users get chimeras.** A chimera is App² locked to one subapp, with its own name, icon and application ID. A chimera is a *build output of the App² repo*, not a separate product.
- **Target 99% of stable subapps packaging successfully without extra manual testing.** App² Stable and chimeras share the runtime path and automated checks. Package identity, OS grants, storage, signing and update availability can differ.

### Distribution

| Channel | Who | Updates |
|---|---|---|
| **App² Stable / Dev** (GitHub Releases) | Developers and early users | App² updates itself. Subapps follow `main` (Stable) or `dev` (Dev) |
| **Chimera, GitHub build** | End users | Updates itself: content from the repo's `main`, APK from its releases |
| **Chimera, store build** (Play, F-Droid, App Store) | End users | Only through the store. The self-updater and `REQUEST_INSTALL_PACKAGES` are not compiled in |

### Permissions: frictionless, OS-only
- If Android (or iOS) gates something behind a permission, the bridge has **one call that triggers the OS prompt** (or opens the OS settings screen for special access), plus a state query. Nothing else: no App² dialog before or after it, no stored App² grant.
- If the OS gates nothing (Internet, AI requests, storage, speech, translation, sharing, Save as, file pickers), **there is no permission and no bridge call for one**.
- Current OS permissions and their bridge calls:

  | OS permission | Bridge |
  |---|---|
  | `POST_NOTIFICATIONS` (Android 13+), iOS notification authorization | `notifications.requestPermission()` / `hasPermission()` (exists) |
  | `SCHEDULE_EXACT_ALARM` (special access) | `alarms.canScheduleExact()` / `openExactAlarmSettings()` (exists as `app2:alarmperm`) |

  A future capability that needs a new OS permission (camera or microphone for `getUserMedia`, location) follows the same rule. The runtime maps the WebView's own permission request straight to the OS prompt, with no extra layer.
- App² and chimeras use the same OS permission bridge. Authorization follows the installed app’s identity and the permissions declared by its build.

```mermaid
flowchart LR
  subgraph repo["App² repo"]
    spec["Contract: bridge.js + PACKAGING.md + level"]
    rta["Android runtime"]
    rti["iOS runtime"]
    host["App² host: library, import, updates"]
    shell["Chimera shell: one bundled subapp"]
    cli["chimera build"]
  end
  spec --> rta & rti
  rta --> host & shell
  rti --> host & shell
  sub["subapp repo + chimera.json"] --> cli --> shell
  shell --> gh["GitHub build: self-updating"]
  shell --> store["Store build: store updates only"]
```

## Steps

### 1. Write the direction down (docs only)
- **appapp**
  - `README.md`: "a thin layer that runs web apps on Android and iOS". End users install chimeras. App² Stable and Dev are for trying and developing subapps.
  - `AGENTS.md` §1, `docs/ARCHITECTURE.md`: the identical-runtime rule, the OS-only permission rule, and chimeras built from this repo.
- **Starter `PACKAGING.md`**
  - Say "the host" instead of "App²" where it means any embedding app.
  - Add a "Permissions" section stating the rule and listing the OS permission calls.
  - Add a "Becoming a chimera" section: `chimera.json`, and the two build types.
- **chimera** `README.md`: points to the App² repo (see step 4).

### 2. OS-only permissions (`appapp/runtime`, `appapp/app`)
- **Delete the grant system**: `grants/SubappGrants.kt`, `grants/SubappGrantStore.kt`, the stored prefs (wiped once at startup), and the checks in:
  - `AiWebMessageBridge`, `AppAiManager`, `AiServices` (no "allow AI" prompt, no "AI is turned off" error)
  - `NativeStorageBridge`, `ScheduledNotificationReceiver` (notifications gated only by `areNotificationsEnabled()`)
  - `RuntimeSession` (no Internet gate: Android gates nothing, so neither do we)
  - `SettingsWebMessageBridge` (`notifGranted` becomes the OS state)
  - `UpdateReviewCopy`, `UpdateController` (no "permissions kept" summary)
- **Remove paid-model spending consent** in `AiServices.setAllowPaid` and remove the native confirmation flow. The bridge applies the requested setting directly, without requiring the subapp to prompt.
- **Delete App²'s permission screens**: `SubappPermissionsDialog.kt`, `SubappNotificationsDialog.kt`, the app menu → Permissions entry, the README "Permissions" row and the `PERMISSIONS` settings section.
  - What remains is the OS state with "Open system settings".
- **Bridge contract**
  - `hostSettings.permissionState()` returns OS state only: `notifications`, `exactAlarms`.
  - `setPermission`, `openPermissions` and `openNotifications`: keep for one level as a no-op or "open the OS settings", then remove.
  - Add `host.capabilities()` (which bridge features this host offers) so subapps feature-detect instead of comparing levels.
- **Chimera**: remove `ChimeraBundleInstaller.grantSetter`, the `SubappGrants` use in `ChimeraApplication`, and `capabilities` from `chimera.json` and its schema. The OS permission list is the same as App²'s (see step 3).
- **Tests**
  - Delete `SubappGrantStoreTest`, `UpdatePermissionDeviceTest` and the grant setup in AI device tests.
  - Update `SettingsWebMessageBridgeTest` and `UpdateWebMessageBridgeTest`.
- **Subapps**: remove `setPermission` and in-app permission toggles. In LingoMage that is `js/host-permissions.js`, `service-detail.js` and the i18n strings. Keep only the OS notification and alarm state.

### 3. One runtime path for App² and chimeras
Use the shared runtime to meet the 99% packaging target.
- **Move the runtime activity into `:runtime`.** `SubappRuntimeActivity` (App²) and `ChimeraMainActivity` (Chimera) become one `RuntimeActivity`. The embedding app only supplies identity and which subapp to open.
- **One shared `RuntimeHost` implementation.** Move AI providers, theme sync, settings capabilities, data backup and update status into shared runtime code. Hosts supply:
  - identity (name, icon, link scheme, application ID)
  - where the subapp comes from (library vs. bundled)
  - the updater (library sync, chimera self-update, or none for store builds)
- **Shared manifest defaults.** Declare the Android permissions used by the shared runtime. Validate the final merged manifest against each distribution flavor and test the behavior of any capability omitted from that build.
- **Single-app mode is first-class.** `legacySingleAppId` becomes `RuntimeHost.fixedAppId`. The `<id>.app.local` origins and `subapps/<id>/` storage are unchanged, so data and AI scoping work the same.
- **De-brand the runtime.** No user-visible "App²" or "library" text in `:runtime` (notification channel names, AI request notifications, log hints such as "app menu → Permissions", update copy). Names come from `RuntimeHost`.
- **Parity checks in CI.** Run the same instrumented Starter Demo tests for storage, notifications, AI with a fake provider, sharing and Save as against App² Stable, a GitHub chimera and a store chimera. Test flavor-specific update availability. Inspect the built store artifact to verify that both the content and APK updaters and `REQUEST_INSTALL_PACKAGES` are absent.

### 4. Build chimeras from the App² repo
Move the build path into App². Retire the separate repo after replacement builds and the user migration are verified.
- **Move into `appapp/`**
  - `chimera` CLI (Python) and `schema/chimera.schema.json` go to `appapp/chimera/`.
  - The Android shell (`chimera/android/app`) becomes the Gradle module `appapp/chimera-android`, depending directly on `:runtime` from the checked-out App² revision.
  - The iOS targets and runtime go to `appapp/chimera-ios` (step 7).
  - Tests: `chimera/tests` go to `appapp/chimera/tests`, run by `check.yml`.
- **Command**: `./chimera/chimera build <subapp> --platform android --flavor github|store [--dev]` from the App² repo.
- **Reproducible releases.** Pin the exact App² and subapp commit SHAs tested for each release, have CI check them out explicitly, and record both in the build metadata. Stable uses a tested Stable runtime revision and Dev uses a Dev revision. Validate `minimumHostLevel` separately as a compatibility check.
- **Reusable workflow**: `appapp/.github/workflows/chimera.yml` (`workflow_call`) builds from the pinned revisions.
  - On a `v*` tag: build a signed GitHub chimera and a store bundle (AAB), then attach both to the subapp's release.
  - On a `chimera-dev-*` tag: build the Dev chimera.
- **`chimera.json`** keeps only the build-time facts: identity (application ID, bundle ID, name, icon), AI provider list, orientation, settings entry (`integrated` or `none`; subapps draw their own settings) and signing reference.
- **Done (code):** the separate `chimera` repo is retired. Its Android and iOS build code now lives in `appapp/chimera`, `appapp/chimera-android` and `appapp/chimera-ios`; its `dev` branch holds only a README pointing here. **Pending (owner):** archive `javiercmh/chimera` on GitHub.

### 5. Two chimera flavors (`chimera-android`)
- **`github`**
  - Keep `ChimeraUpdates` bound to the configured publisher and track. Require explicit confirmation before changing publisher identity. Apply content updates with the managed/seed rules after a backup and verify release APKs against GitHub's SHA-256.
  - Includes `REQUEST_INSTALL_PACKAGES`.
  - The update UI is drawn by the subapp (`updates.review` and friends), with `ChimeraUpdateSheet` as fallback.
- **`store`**
  - No updater code, no `REQUEST_INSTALL_PACKAGES`, no content download.
  - `host.capabilities()` reports no updates, so subapps hide their update UI.
- iOS has only the store flavor (plus TestFlight). Sideloaded GitHub builds on iOS are out of scope.

### 6. App² stops being a store (`appapp/app`)
**Done.** Only App² Stable overrides a saved source, reading `dev` as `main`; feature branches and pinned commits are kept. No chimera or store links exist yet for Working Hours and B-log, so the README links their Releases pages.

- **The variant sets the track**: App² Stable follows each subapp's `main`; App² Dev starts on `dev` and can follow any branch. Remove the per-app "Get updates from Stable/Dev" switch, the same way chimeras already fix the track by the installed app.
- **Remove Discover**: `marketplace/`, `assets/catalog/`, the Discover tab and pager, catalog refresh, and the listing section of `CONTRIBUTING.md`. Replace the README's app list with links to each subapp's chimera releases and store pages.
- **Keep, for trying and developing subapps**: the library, import (GitHub, ZIP, starter template), subapp updates on the variant's track, shared AI setup, home-screen shortcuts, data-only JSON backup, and App² self-update.
- **Simplify routine subapp updates.** Offer updates on the installed track and keep the installed source binding. Require explicit confirmation before accepting a publisher identity change. Preserve managed/seed rules and the backup before updating.
- **Full-library backup ZIP and version-history settings**: keep them as they are. They don't conflict with the direction; it's your call, and they can be left for later.
- **Migration for current App² end users** (in the same release): no need for explicit guidance. They can already export their data and restore it from the chimera that supports it through the existing `chooseRestore`/`applyRestore`. AI credentials are not transferred; the chimera asks the user to connect again.

### 7. iOS in the same repo
**Done**, with one deviation: iOS keeps a consent prompt before content is sent to a third-party AI provider (App Store guideline 5.1.2), withdrawn by removing the AI service. iOS has no host settings screens. Parity tests cover storage and notifications; AI, sharing and Save as are not automated on iOS.

- **Done:** `chimera/ios` (`AppAppCore`, `AppAppRuntime`, the library prototype and the standalone target) moved to `appapp/chimera-ios`, with the guide in [CHIMERA_IOS.md](CHIMERA_IOS.md). `./chimera/chimera build --platform ios` uses it directly from the same App² checkout, with no submodule or pinned version.
- Keep one bridge contract and level for both platforms.
- Keep a capability matrix (Android / iOS) in `PACKAGING.md`, matching what `host.capabilities()` reports.
- iOS permissions follow the same rule: notification authorization through `requestAuthorization`, nothing else.
- Run the same Starter Demo parity test on iOS (`swift test` with real WebKit, plus the existing UI tests).

### 8. Subapp repos (`lingomage`, `working-hours`, `b-log`, starter template)
- Remove grant-era code (step 2), and use `host.capabilities()` for the update UI.
- Add `chimera.json` (`working-hours`, `b-log`) and the reusable chimera workflow (all three).
- READMEs: install the chimera (GitHub or store) or use it through the App², which is meant for developers and early testers.

### 9. Release order
1. **App² 1.19 (Stable and Dev)**: steps 1–3, with compatibility no-ops for removed calls. Land the chimera build tooling and flavor checks from steps 4–5 before tagging the runtime revision.
2. **Chimeras built from App² 1.19** (steps 4–5): LingoMage, Working Hours and B-log GitHub builds, then store submissions.
3. **App² 1.20**: remove Discover.
4. **App² 2.0**: remove the deprecated bridge calls, bump the host level, and add iOS (step 7) when parity tests pass.

## Risks
- **Hidden App²-only behavior.** Anything that works because of the library (multiple apps, shared prefs, App² strings) breaks the "99%" promise. Step 3's single runtime activity, shared host base and CI parity test are the guard.
- **Store policies**
  - Before implementing store manifest rules, verify the current requirements for `SCHEDULE_EXACT_ALARM` and `USE_EXACT_ALARM` separately. Define and test the fallback for store builds without exact alarms.
  - App Store review of WebView-based apps.
- **Contract breaks**: removing `setPermission` and the host permission screens is a major change for older subapps. The no-op period in 1.19 softens it.
- **AI credentials** do not move from App² to a chimera, so users have to sign in again.
