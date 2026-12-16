# App² privacy policy

Effective date: 11 November 2026. This policy covers the App² Android application
(`com.wynh.appapp`) published by Javier Melo. App² has no developer-operated servers, accounts,
analytics, advertising or crash reporting. The developer does not receive your data.

## What stays on your device

- **Subapps and their files.** Code, data files, images, icons and `app.log` for each subapp
  are stored in App²'s private app storage. Workspace history snapshots and native key-value
  state are stored there too.
- **Settings and reminders.** App² settings and scheduled notifications are stored locally.
- **AI credentials.** ChatGPT sign-in tokens, OpenRouter and Gemini API keys, and custom endpoints' URLs and API keys are encrypted with
  Android Keystore keys and kept in no-backup storage. They are never written into a subapp
  workspace, snapshot, export or backup, and subapps cannot read them.
- **Backups.** App² opts out of Android cloud backup and device transfer. Exports and
  full-library backups are ZIP files you create and save where you choose. They contain
  workspace files and data, not credentials.

Deleting a subapp removes its files, history, state and reminders. Uninstalling App² or
clearing its storage removes everything App² stores.

## What leaves your device, and only when you use it

| Feature | Sent to | What is sent |
| --- | --- | --- |
| ChatGPT connection | OpenAI (`auth.openai.com`, `api.openai.com`) | Sign-in through OpenAI; then, for each generation a subapp starts with your permission, its instructions, input and any photos it attaches. Requests ask OpenAI not to store responses (`store: false`). OpenAI's own privacy policy applies. |
| Custom endpoints | The services whose URLs you entered | Your API key, model catalogue requests, and each generation's instructions, input and any photos the subapp attaches. Each service's own terms apply; App² does not control it. |
| Gemini connection | Google (`generativelanguage.googleapis.com`) | Your Google AI Studio API key, model catalogue requests, and each generation's instructions, input and any photos the subapp attaches. Google's Gemini API terms and privacy policy apply. |
| OpenRouter connection | OpenRouter (`openrouter.ai`) and the model provider it routes to | Your API key, model catalogue requests, and each generation's instructions, input and any photos the subapp attaches. OpenRouter's and the routed provider's policies apply. |
| GitHub import and Update app | GitHub (`api.github.com`, `raw.githubusercontent.com`) | Requests for the public repository you choose. No GitHub account is used. |
| Catalog refresh & Discover install | GitHub (`api.github.com`, `raw.githubusercontent.com`) | Requests for App²'s public subapp catalog when you tap Refresh, and the selected public repository when you install a subapp. No catalog requests run on launch or in the background. |
| Manual update check | GitHub (`api.github.com`, `raw.githubusercontent.com`) | Requests for App² release metadata and the configured public repository/branch and manifest of linked subapps. No workspace contents or credentials are uploaded. Confirmed update versions and commits are cached locally. |
| App² update | GitHub (`api.github.com`, `github.com`, `release-assets.githubusercontent.com`) | The list of changes when you open an App² Dev update, and the published APK when you tap Download and install. Android asks you before installing it. |
| Sharing | The app you select in Android’s Sharesheet | Text or a UTF-8 file supplied by a subapp. The receiving app’s policy applies. Temporary shared files are kept in App²’s cache and swept after 24 hours on startup or subsequent use; Android may remove them earlier. |
| Save as | The location you choose in Android’s document picker | A file a subapp generated or stores in its workspace. A snapshot is kept in App²’s cache only until the write ends, the picker is dismissed, or one hour passes. |
| Translation | The Android translation app you pick | The text you chose to translate. That app's policy applies. |
| Text to speech | Your device's configured speech engine | Text a subapp asks to speak. Some engines use online voices. |
| Subapp network access | Hosts a subapp loads or contacts | Whatever that subapp sends. Subapps are code you or their authors wrote; App² does not review them. Only install subapps you trust. |
| Links | Your browser | The address of a link you open. |

App² sends nothing in the background on its own. AI requests continue under a visible
notification with a Cancel action if you switch apps while one is running.

## Subapps

Each subapp starts with no permissions. App² asks before a subapp may use AI or send
notifications, and keeps subapps offline (only their own files) unless you allow Internet for that
app in the library: app menu → Permissions. You can revoke any permission at any time.

Subapps are web apps that run inside App². Their authors, not App²'s developer, decide what a
subapp does with the data you enter. App² isolates each subapp's files and browser storage from
other subapps and restricts what native features they can reach, but a subapp can still use the
data you give it and any access you grant it.

## Children

App² is a developer tool and is not directed at children.

## Changes and contact

Changes to this policy are published in this file in the App² repository, with a new effective
date. Questions or requests: open an issue at <https://github.com/Javiercmh/appapp/issues>.


### Network-filter limits and recovery metadata

Internet is off for newly imported apps. Enabling it gives the app broad web networking; host-name and literal-IP filtering does not establish complete local-network isolation. Code with Internet allowed can transmit its workspace data to the destinations it contacts. App² does not claim that this filtering controls every DNS, redirect, or request path.

Native GitHub import metadata retains the public repository/folder URL without query or fragment and the pinned commit beside the workspace. It contains no provider credentials and is not part of subapp exports. Recovery rebuilds library registration from existing workspace directories; it does not upload their contents.
