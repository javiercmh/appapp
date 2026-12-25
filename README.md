# App²

**App² is a thin native layer for web apps on Android, with iOS support planned.** App² Stable and Dev are for running stable and development versions of subapps side by side in their respective hosts. The roadmap makes standalone chimeras, each bundling one web app, the main way end users install apps. See the [vision plan](docs/VISION_PLAN.md).

Import an app from GitHub or a ZIP file, launch it from your home screen, and back it up on your phone. Apps can use Android features like notifications and text-to-speech, and even AI through your own account. App² is not an app store: App² updates each app from its repository’s `main` branch, while App² Dev starts on `dev` and lets you pick any branch.

<p align="center">
  <img src="docs/images/appapp-library-phone.png" width="26%" alt="Your apps: installed subapps with unified top-bar refresh, import, settings and drag-to-reorder">
  <img src="docs/images/appapp-settings-phone.png" width="26%" alt="Settings: grouped AI services, subapp backup, version history, notifications and updates">
</p>
<p align="center"><sub><b>Your apps</b> · <b>Settings</b></sub></p>

## Download

Get the latest APK from [Releases](https://github.com/javiercmh/appapp/releases/latest) and open it on your phone. App² runs on **Android 8.0 or newer**.

## Get started

1. Open App², tap **+ Import** in the top bar, and import a ZIP file, paste a public GitHub repository or folder link, or start from the **Starter Demo** template.
2. Tap an app to run it. Its menu has **Add to home screen**, **Configure app**, **Backup & Restore**, **Update app** and **Delete**. Hold and drag any app in **Your apps** to reorder.

## What you can do

| | |
| :--- | :--- |
| 📥 **Import** | Add any app (called a *subapp*) from a ZIP file or a public GitHub repository. |
| 🔄 **Update** | Pull new versions from GitHub after reviewing them. Your data is kept. |
| ⚙️ **Configure** | Change an app’s name, description and icon. |
| 🗂️ **Backup & Restore** | Save or restore a version of an app, export it to your phone, or share it as a ZIP. |
| 🏠 **Launch** | Each app gets its own home-screen shortcut and screen. |
| 💾 **Save files** | Each app has its own private folder for notes, settings, photos and other data. |
| 🔔 **Use Android** | Notifications, scheduled reminders, photo and file selection, sharing, Save as and text-to-speech. |
| ✨ **Use AI** | Connect ChatGPT, OpenRouter, Gemini, Claude or any OpenAI-compatible endpoint once in **Settings → AI**. Every app can use it; your credentials never enter an app’s files. |

## Apps

End users install an app as a chimera: a standalone app that bundles App² and that one app. Published builds appear on each app's Releases page; none of these apps is in an app store yet.

- **LingoMage**: learn languages with AI stories that match your interests and reading level. [Source](https://github.com/javiercmh/lingomage) · [Releases](https://github.com/javiercmh/lingomage/releases)
- **Working Hours**: track shifts, breaks and overtime, with end-of-day reminders. [Source](https://github.com/javiercmh/working-hours) · [Releases](https://github.com/javiercmh/working-hours/releases)
- **B-log**: log bouldering sessions on your gym's map by difficulty and hold colour. [Source](https://github.com/javiercmh/b-log) · [Releases](https://github.com/javiercmh/b-log/releases)
- **[Starter Demo](app/src/main/assets/starter_template/)**: included in App². Shows storage, photos, notifications, speech and AI, with a guide to building your own app.

To try or develop one of them in App², paste its source link into **+ Import**. Each app has its own licence.

## Updates and backups

- **Check for updates:** tap the refresh icon (`↻`) in the top bar to check App² and linked subapps together, or enable **Check for updates automatically** in **Settings → About** (or any update dialog) to get a non-intrusive top banner inside subapps when an app or App² update is ready. Inside any supported app, open its own Settings to check status and launch App² update review directly. If an App² update is found in the library, a compact banner appears at the top; tap **Review** to see what’s new and **Download and install** to get it (the first time, Android asks you to allow installs from App²); if subapp updates are found, affected cards show an update badge and a **Review** prompt appears. You can also open the full status dialog anytime from **Settings → About → Check updates**. App² Dev checks Dev releases and each app’s chosen branch.
- **Review subapp updates:** tap **Update available** on an app to see what’s new and update it, or **Review** (**Review updates** in Settings) for all available updates, ticked and installed with one **Update**. When App² is new too, it is in the same list: App² installs first and the apps follow when you open it again. An update that needs your attention, such as one that replaces code you edited, always asks first. Checks run only when requested; changes to an app's managed files count as an update even with the same version number, while unrelated repository commits do not.
- **Update an app:** start updates directly from an app's own Settings (when integrated), or open its menu in **Your apps** → **Update app**. The code is replaced and your data is kept.
- **Restore an earlier version or back up data:** use **Export / Restore data (JSON)** inside an app's own Settings for portable JSON data backups, or open the app menu → **Backup & Restore → Versions** in App² for full workspace version history and ZIP export. App² saves a version before and after every update, and you can save one yourself at any time.
- **Back up everything:** **Settings → Apps & data → Subapp backup** saves all your apps, with their data, in one ZIP (**Back up** / **Restore**). Restoring adds them as new copies. App² settings, reminders and AI credentials are not included.

## Try App² Dev

App² Dev installs next to App² with its own data, so you can try new features early. Get it from a [Dev prerelease](https://github.com/javiercmh/appapp/releases).

## Make your own app

Apps are plain HTML, CSS and JavaScript. Start from the [Starter Demo](app/src/main/assets/starter_template/): in App², tap **+ Import → Start from template**, or copy that folder into a new repository.

**For an agent building or editing a subapp:** read the [subapp author guide](app/src/main/assets/starter_template/AGENTS.md),
then the relevant section of the [runtime contract](app/src/main/assets/starter_template/PACKAGING.md).
The repository-root `AGENTS.md` is for Android host development.

For file workflows, [open a phone file](app/src/main/assets/starter_template/PACKAGING.md#choosing-a-file-from-the-phone),
[save an export](app/src/main/assets/starter_template/PACKAGING.md#save-as), or
[share with another app](app/src/main/assets/starter_template/PACKAGING.md#sharing).
Records and settings belong in [workspace data files](app/src/main/assets/starter_template/PACKAGING.md#storage-and-persistence).

To preview an app in your browser (Python 3.9+), run this from the app’s folder (or point it at the starter):

```sh
python3 app/src/main/assets/starter_template/dev_server.py --mock-ai
```

Then open [localhost:8888](http://localhost:8888).

### Put it on your phone

1. Push the app to a **public** GitHub repository, with `index.html` and `manifest.json` at its root.
2. In App², tap **+ Import** and paste the GitHub repository link.
3. To get updates from GitHub, add an `app2Update` block to `manifest.json` ([publisher contract](docs/SUBAPP_UPDATES.md#publisher-contract)). Without it, the app still runs, but cannot be updated in place.

## Contribute

To improve App², see [CONTRIBUTING.md](CONTRIBUTING.md).

## Build App²

To build the Starter Demo in both Android Chimera flavors and run the shared runtime checks, see the [Android runtime parity guide](docs/CHIMERA_ANDROID.md). iOS chimeras are built from [`chimera-ios/`](chimera-ios/README.md); see the [iOS guide](docs/CHIMERA_IOS.md).

Needs JDK 17 or 21:

```sh
./gradlew :app:assembleDebug
```

Run the unit tests with:

```sh
./gradlew :runtime:testDebugUnitTest :app:testDebugUnitTest
```

Before contributing, enable the tracked pre-push hook, which runs Android lint:

```sh
git config core.hooksPath .githooks
```

Developer documentation is indexed in [docs/README.md](docs/README.md).

## License

[MIT](LICENSE). Third-party notices are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

You can do whatever you want with App². One personal request: please don’t put ads, non-consensual trackers or other invasive code in your apps.
