# App² Runtime Packaging Contract

The starter runs as plain HTML, CSS, and JavaScript inside App²'s Android WebView. The host exposes
native capabilities through `window.AndroidStorage` (also aliased as `window.AndroidMemory` and
`window.AndroidNotification`). The bundled `js/bridge.js` is the only file that should call it.

Only top-level documents and same-origin frames of `https://<subapp-id>.app.local` receive these
objects. They are installed before page scripts run and call one token-protected native interface;
iframes of other origins (including opaque `sandbox` and `srcdoc` frames without
`allow-same-origin`) and external web pages have no storage bridge, and raw calls from them are
rejected. Methods stay synchronous with the same names, argument counts and return types (the one
exception is `writeFileAsync`, which returns a Promise); a call with the wrong argument count or
type (for example `null` where a string is expected) throws.
Main-frame navigation cannot leave the app origin: a tapped `http(s)`, `mailto:` or `tel:` link
opens in another Android app, and other navigations are blocked. `file://` and `content://` URLs
are not loadable.

Each saved subapp runs at its own stable origin, `https://<subapp-id>.app.local/`. Files, browser
storage, bridge key-value state, notifications, and scheduled reminders are isolated by subapp ID.
The ID stays stable when the manifest name changes. Relative asset URLs and module imports continue
to work, and ZIP operations apply only to the selected app.

## Start here

This is the **subapp-facing** contract. Host development instructions live in the App² repository's
root `AGENTS.md`; subapp authoring instructions are in the starter's `AGENTS.md` alongside this file.
The matching `js/bridge.js` is the implementation of the public JavaScript helpers. An installed
app's docs and wrapper are copies, not live links: host updates do not rewrite existing workspaces.
Adopt new wrapper methods explicitly, preserve app-specific adapters, and feature-detect support.
The [GitHub development reference](https://github.com/javiercmh/appapp/blob/dev/app/src/main/assets/starter_template/PACKAGING.md)
can describe unreleased features; its presence does not prove the installed host supports them.

| Need | Interface / section |
| --- | --- |
| Store records and settings in the app | [Storage and persistence](#storage-and-persistence); limits and file layout in [Storage limits](#storage-limits) |
| Open a phone file for the subapp to read | HTML file input; [choosing a file](#choosing-a-file-from-the-phone) |
| Export to a user-chosen phone folder | `save.text/file`; [Save as](#save-as) |
| Send text or a text file to another app | `share.text/file`; [sharing](#sharing) |
| Generate text using the user's configured provider | `ai`; [AI guide](#subapp-ai-guide) |
| Manage theme, providers, alerts, JSON backup & permissions inside the subapp | `hostSettings`; [Integrated host settings](#integrated-host-settings) |
| Speak text / open a translator | `speech` / `translation`; [speech](#text-to-speech), [translation](#device-translation) |
| Read the text of a photo on the device | `textRecognition`; [text recognition](#on-device-text-recognition) (optional; not on Android) |
| Show notifications while closed | [Scheduled notifications](#scheduled-notifications) |
| Distribute or update the whole subapp | [Package and manifest](#app-package-and-manifest), [GitHub updates](#native-github-subapp-updates) |
| Test without Android | [Browser development](#starter-demo-browser-development) |

File opening, internal persistence, saving an export, outgoing sharing and installing a subapp
are distinct operations. There is no `AppIncoming` channel, incoming-share manifest opt-in or
printing API. File input needs no native bridge. The asynchronous host channels (`AppAI`,
`AppSettings`, `AppSpeech`, `AppTranslation`, `AppTextRecognition`, `AppUpdates`, `AppShare`, `AppSave`) accept only the owning origin's
main frame; the synchronous storage aliases also work in same-origin frames.

Import helpers from `./bridge.js` in a module under `js/`, or `./js/bridge.js` in a root-level script.
Never invent a `bridge` global or assume every native method has a named wrapper export.

## App package and manifest

App² runs static HTML/CSS/JavaScript. The starter needs no build step; an existing project's build
pipeline must produce static assets that are shipped in the package. Bundle dependencies locally
for offline use; a development server, Node runtime, bare module resolver or TypeScript compiler
is not supplied inside App².

A portable package has `index.html` and `manifest.json` at its root, rather than inside an enclosing
folder. A minimal manifest is:

```json
{
  "name": "My app",
  "short_name": "My app",
  "version": "1.0.0",
  "main": "index.html",
  "files": ["index.html", "manifest.json", "css/style.css", "js/app.js", "js/bridge.js"]
}
```

Keep `main` valid and `files` current as an inventory, including locally imported modules and
assets. `files` is not an import/export allowlist or an access-control list: GitHub folder import
reads the selected repository tree, ZIP import reads the archive, and export uses the user's file
selection. Put only distributable files in the published folder or ZIP. A missing module can
break startup even if it works in a repository checkout. The app name
and version are metadata, not the installed subapp ID. Optional icons use local asset paths;
keep identity handling and publisher-update metadata consistent with the existing app.

Initial ZIP and GitHub imports are bounded to 1,024 entries, 8 MiB per file and 32 MiB total.
These distribution limits differ from runtime storage caps. Keep the chosen folder/archive small;
large assets cannot be made importable by listing them in `manifest.json.files`.

Ship blank seed data when needed, never personal records, logs, credentials or development
preferences. Do not reset an existing user's `data/` on startup. Host text-history restore does
not roll back arbitrary binary assets; use full backups for those. For GitHub updates, distinguish
managed code from seed/user data as explained in [Native GitHub subapp updates](#native-github-subapp-updates).

## Storage and persistence

**Store all domain records and user settings in plain files under `data/`.** This makes them
inspectable, exportable and eligible for supported text snapshots. `localStorage`, IndexedDB and
native key-value preferences exist but are not substitutes for portable workspace files.
The starter still contains legacy preference examples; new features should use JSON files.

The following named exports exist in `js/bridge.js`; all but `writeFileAsync` are synchronous:

| Helper | Result / use |
| --- | --- |
| `readFile(path)` | UTF-8 text; `""` means missing, empty or native read failure |
| `writeFile(path, textOrObject)` | Boolean; objects are saved as compact JSON by the wrapper |
| `writeFileAsync(path, textOrObject)` | Promise of a Boolean; same result and limits as `writeFile`, but the page blocks far less for large files. See [writing large files](#writing-large-files) |
| `appendFile(path, lineOrObject, maxBytes = 1048576)` | Boolean; appends one line to a bounded log (`data/events.jsonl`). See [event logs](#event-logs) |
| `writeFileBase64(path, base64OrDataUrl)` | Boolean; writes decoded binary bytes |
| `deleteFile(path)` | Boolean |
| `listFiles()` | Array of `{name, size, lastModified}`; names include relative nested paths |
| `storageStats()` | Object with `usableSpaceBytes`, `totalSpaceBytes`, `appFilesCount`, `appFilesBytes`; native also supplies `filesDir` |
| `savePref(key, value)`, `loadPref(key, fallback)`, `removePref(key)` | Legacy key-value helpers; not for new domain data/settings |
| `notify(title, message)`, `hasNotificationPermission()`, `requestNotificationPermission()` | Notification helpers; see permissions below |

The native storage aliases additionally expose `fileExists(path)`, `readFileBase64(path)`,
`saveState(key,value)`, `loadState(key,defaultValue)`, `removeState(key)`, `clearAllState()`,
`getStorageStats()`, `appendFile(path,text,maxBytes)` (all three arguments required),
`writeFileAsync(path,text)`, `showNotificationWithId(id,title,message)`, `cancelNotification(id)` and
`openNotificationSettings()`. These are **not all named wrapper exports**. When needed, add a
small feature-detected helper inside your app's `bridge.js`; keep raw native access out of UI and
storage-model modules. Always pass both arguments to native `loadState`.

Every file call has a size cap; see [Storage limits](#storage-limits) before choosing a file layout.
Validate size before loading large imports; downscale images before converting them to base64.
Native calls block the JS thread (`writeFileAsync` only while it hands the text over). Binary data
must not go through `writeFile` or it will be UTF-8 encoded as text.

Use paths made of `A-Z a-z 0-9 . _ -` segments joined by `/`; other ordinary characters map to `_`
for compatibility. Empty paths, `..`, backslashes, control characters and symbolic links are
rejected. Limits are 512 UTF-16 units per path, 255 per segment and 16 segments. Parents are
created when writing. Check every write's Boolean result: `false` is not success.

Treat a missing file, a corrupt file and a valid empty collection as different states. Validate
schema and version before publishing loaded data to the UI. Keep malformed data intact for
recovery, and do not automatically save an empty replacement. Compute edits on a copy and update
the displayed state only after the write succeeds; keep unsaved edits available on failure.
`listFiles().some(file => file.name === path)` checks existence with all supplied wrapper backends,
whereas native `fileExists` needs an app-specific adapter. Neither check proves a file is absent
while the workspace is reserved or a page is stale: native reads/existence checks/listings return
failure values in those states. If previously loaded data disappears, keep the known state and
retry or reload instead of initializing an empty replacement. On first load with ambiguous storage,
show a recoverable loading/error state and require deliberate initialization of new data.
The starter notes demo currently falls back to an empty array on corrupt JSON; do not copy that
fallback into production persistence without adding recovery and blocking destructive saves.

Atomic replacement protects a single file, not a multi-file transaction. Use app-level recovery
or a single JSON document when several records must change together.

### Storage limits

| What | Limit | When exceeded |
| --- | --- | --- |
| One text file (`readFile`, `writeFile`, `writeFileAsync`) | **16 MiB of UTF-8** | write returns `false` / read returns `""`; the reason is in `app.log` |
| One binary file (`readFileBase64`, `writeFileBase64`) | **6 MiB decoded** | same |
| One `appendFile` call | 64 KiB; the file is kept under `maxBytes` (4 KiB to 16 MiB, default 1 MiB) | call returns `false`; oldest lines are dropped as the file fills |
| All files of the workspace (bridge writes) | **512 MiB** | write returns `false` |

The 16 MiB cap is per file and is not a target. Every save rewrites the whole file, so the cost of
a save grows with the file, not with what changed: on a mid-range emulator a 15 MB file takes about
0.4 s to write synchronously and 0.5 s to read, freezing the page each time. A design that keeps
everything in one growing file (all stories in `data/stories.json`, every session in
`data/usage.json`) gets slower with every record and eventually has its writes refused.

**Split growing data into one file per record.** For example `data/stories/<id>.json` for each
story, plus a small `data/stories/index.json` listing `{id, title, updatedAt}` for the library
screen. Load the index at startup, load a record when it is opened, and save only the record that
changed. Aim to keep individual files well under 1 MiB. Hundreds or thousands of files are fine.
Keep records that must change together in one file (see atomic replacement above).

**Write when data changes, not on a timer.** Debounce saves (for example 2 to 5 seconds after the
last change) and flush on `visibilitychange` to `hidden` or `pagehide`. Skip the write when nothing
changed. Rewriting an unchanged file every 30 seconds costs a full write each time.

**Write compact JSON.** The wrapper's `writeFile(path, object)` writes compact JSON; pretty-printing
(`JSON.stringify(value, null, 2)`) made real data 60 to 85% larger, which every write, read and
saved version pays for. Pass a string if you need exact formatting.

#### Event logs

Data that only grows, such as reading time every 30 seconds, usage sessions or a lookup history,
belongs in an append-only log rather than a JSON document that is rewritten each time:

```js
import { appendFile, readFile } from './bridge.js';
appendFile('data/reading.jsonl', { story: id, at: Date.now(), ms: 30000 });   // one JSON line
const entries = readFile('data/reading.jsonl').split('\n').filter(Boolean)
  .flatMap(line => { try { return [JSON.parse(line)]; } catch { return []; } });
```

Each call appends one line (a newline is added when missing) and costs the same however large the
file is. When the file would pass `maxBytes`, the oldest whole lines are dropped until about half
remains, so size the limit for the history you need and summarize older data into a small JSON
file if you must keep it. An append interrupted by a crash can leave an incomplete last line; the
next append starts on a new line, and readers should skip lines that do not parse, as above. Use
the `.jsonl` extension: logs are not part of text version history (see below), but they are
included in ZIP export and full-library backup.

#### Writing large files

`writeFileAsync(path, content)` takes the same arguments and limits as `writeFile` and resolves to
the same Boolean. The page blocks only while the text is encoded and handed over; the disk write
happens in the background. Measured on an emulator, a 15 MB save blocked the page for about 0.16 s
instead of 0.4 s, and a 1 MB save for about 15 ms instead of 80 ms. Writes from one page are applied
in call order, and synchronous file calls made afterwards (`readFile`, `writeFile`, ...) wait for
them, so reading back right after a `writeFileAsync` returns the new content. Check the resolved
value as you would `writeFile`'s; a write is refused (`false`) when earlier asynchronous writes
still hold more than about 20 MiB. A write that was handed over completes even if the page reloads,
but the reloaded page no longer receives its result. On hosts without native support the wrapper
falls back to a synchronous write and returns a resolved Promise.

#### Version history and backups

App² saves a text version of the workspace when the user saves a version, before and after an
update, before a restore, on import and on app-settings changes; file writes from the app never
trigger one. Each version stores each distinct file content once, so data files that did not change
between versions add nothing. Version history covers known text formats (`.json`, `.txt`, `.csv`,
`.md` and similar), so restoring a version also restores `data/*.json` files unless the user
restores app files only. `.jsonl` and `.log` files are not versioned and keep their current content
on restore. Full version history and all-file ZIP export/restore live in App²; inside a subapp (and in
Chimera standalone builds), your app offers cross-platform data-only JSON backup through
`hostSettings.exportData()` / `chooseRestore()`, covering `.json` files declared in `app2Update.seedFiles`
without executable app code. `js/backup.js` is the Starter Demo's bottom sheet for it.

## Integrated host settings

App² provides native functionality through the bridge and your app draws the interface: prefer the calls that
return results (`exportData`, `chooseRestore`, `ai.services.saveKey`, `setPermission`, `updates.review`) over the
host screens (`openBackup`, `openProvider`, `openPermissions`, `updates.open`), which remain as fallbacks. From level
14 no App² screen is needed; only the system's prompts, installer and pickers, the host's credential sheet for `ai.services.connect()` (and the ChatGPT browser sign-in) remain.

iOS chimeras have no host settings screens at all: `openProvider()` and `openBackup()` reject with `unavailable`, `ai.settingsSupported()` is `false`, and your app draws AI services and backup itself. A chimera's Home Screen icon offers a **Settings** shortcut (Android and iOS) unless `ui.settingsEntry` is `none`: the host dispatches `app2:open-settings` and, for a cold start, also sets `window.app2OpenSettingsRequested`, so handle both. There is no host settings button.

Both App² (host compatibility level 12+) and Chimera expose `window.AppSettings` via `hostSettings`
in `js/bridge.js`, allowing each subapp to integrate host-managed settings natively into its own Settings
UI while credentials remain native and unexported:

- `hostSettings.available`: `true` when `window.AppSettings` is present (`false` on older hosts or browsers).
- `await hostSettings.status()`: returns `{ providers: [{ id, name, connected, enabled, kind?, canAdd? }], active, aiGranted, notifications, backup, dataBackup, permissions, selfPermissions }` (`dataBackup` indicates that the bridged backup calls below are available).
- `await hostSettings.syncTheme(theme, followSystem)`: notifies the host of the active `'dark'` or `'light'` appearance (and whether it follows the OS) so native dialogs and system bars match without reloading the page.
- `await hostSettings.openProvider(providerId, { theme, followSystem }?)`: opens focused setup/configuration for one provider ID (`'chatgpt'`, `'openrouter'`, `'gemini'`, `'claude'`, a saved `'custom'`/`'custom-<id>'` ID, or `'custom:new'`).
- `await hostSettings.openNotifications({ theme, followSystem }?)`: opens Android notification settings for the installed app. Use the exact alarm bridge for special access.
- `await hostSettings.openBackup({ theme, followSystem }?)`: opens the native data-only JSON backup/restore sheet (available when `status.backup === true`, i.e., `manifest.json` declares `app2Update.appId` and `.json` `seedFiles`).
- `await hostSettings.exportData()` (level 14, when `status.dataBackup === true`): opens Android's save picker for the same data-only JSON backup and resolves `{saved: true, name}` or `{cancelled: true}`. No host screen: your app draws the backup interface and reports the outcome.
- `await hostSettings.chooseRestore()` (level 14): opens Android's file picker and checks the chosen backup without changing anything. Resolves `{token, files}` or `{cancelled: true}`; ask the user to confirm, then `await hostSettings.applyRestore(token)` replaces the data files and the page reloads, usually before that reply (`{restored: true}`) arrives. Mark the attempt in `sessionStorage`; after the reload, `await hostSettings.restoreResult()` reports it once: `{restored: true}`, an error with `code`, or `{none: true}`. Errors carry `code`: `busy`, `ai_active` (an AI request of this app is running), `too_large`, `invalid_file`, `unsupported_format`, `wrong_app`, `empty`, `expired` (choose again), `write_failed`, `failed` or `unavailable`. These calls have no wrapper timeout, because the pickers are user-paced.
- `await hostSettings.permissionState()`: returns `{notifications, exactAlarms}` from Android.
- `openPermissions()` remains as an alias for system notification settings. The legacy `setPermission(capability, allowed)` accepts the old keys and returns the OS state with `reload: false`. Use the Android request functions below for permission changes.

Native host dialogs dispatch `app2:settings` (and `chimera:settings`) on `window` when closed; notification
and permission changes also dispatch `app2:notifperm` and `app2:alarmperm`.

The Starter Demo's **Settings** tab demonstrates theme sync, a minimal AI services list built on `ai.services`
(status and Connect; LingoMage has the full version with details, model selection and Disconnect, and the
`ai.openSettings()` fallback applies on older hosts), service removal, notifications, JSON data backup when applicable, permissions, and App updates.

Ordinary static browser previews use the wrapper's localStorage fallback, which is not real
filesystem persistence and does not faithfully represent binary files or Android capabilities.
Use the supplied development server for real workspace file tests; see [browser development](#starter-demo-browser-development).

## Subapp AI guide

AI services are strictly isolated per subapp: each subapp manages, sees, and uses only its own configured AI services (from the subapp's own settings UI through `ai.services`; App² itself has no screen for adding or removing AI services). ChatGPT uses OAuth; OpenRouter, Gemini (Google AI Studio, via its OpenAI-compatible API) and Claude (Claude API, billed to the user's Claude Console credits) each use one native encrypted API key. **Custom endpoints** (any OpenAI-compatible services: HTTPS base URL such as `https://host/v1`—or plain `http://` on a private network—plus API key, using `/models` and `/chat/completions`) are stored natively and encrypted per subapp, verified by listing models, have no reasoning levels, and are billed by each service. You can add multiple custom endpoints; each gets its own provider ID (`custom` or `custom-<id>`). Subapps have no credential controls. **Enabled providers** expose either one enabled provider (`chatgpt`, `openrouter`, `gemini`, `claude`, or a custom endpoint ID) or `combined` (`App² AI`, when 0 or 2+ providers are enabled). Combined is connected when at least one enabled source is connected and lists models from all enabled providers with source labels. Model IDs are opaque, stable and unique within the exposed provider; do not parse them or hardcode model IDs. Explicit calls to hidden providers fail with `provider`.

The native exposure choices depend on the configured providers. Discover the actual exposure with `ai.providers()` rather than assuming every connected source is exposed. An unavailable saved exposure is retained without silently switching providers; a previously selected Combined exposure can still use its remaining connected source.

OpenRouter defaults to explicitly free text models; paid models require the app to opt in with `ai.services.setAllowPaid(true)` (the host shows no confirmation). Missing or unknown prompt/completion prices are excluded from free mode. Optional pricing fields, including per-request fees, must be zero when supplied; their omission is valid. Pricing is refreshed before generation. The catalog includes OpenRouter’s Free Models Router (`openrouter/free`), which chooses an available free model, as well as individual free models. Free models still have quotas and availability limits. ChatGPT consumes plan usage; OpenRouter consumes quota or credits. There is no automatic model/provider fallback or inference retry. OpenRouter advertises an empty `reasoningLevels` list in this version. Connection/exposure changes dispatch `app2:ai:connection`; rediscover the exposed provider and clear unavailable model/reasoning choices. Already-started requests retain their original route and can be retrieved and acknowledged after an exposure change. Disconnecting a source cancels only its unfinished requests; terminal results remain available for saving.

Browser previews have `ai.available === false` and make no AI requests unless a development mock is explicitly supplied. The wrapper keeps `chatgpt` as its omitted-provider default for compatibility; apps using host exposure must discover and explicitly pass the exposed provider ID.

Import `ai` from `js/bridge.js`. `ai.available` means the native channel exists, **not** that an account is connected. All methods below return Promises:

| Method | Resolved value |
| --- | --- |
| `ai.providers()` | `{providers: [{id, name, connected}]}` (one host-selected provider; connection may be false) |
| `ai.models(providerId)` | `{models: [{id: "provider-model-id", name: "Display name", reasoningLevels: ["low", "medium", "high"], group?: "Gemini", label?: "gemini-2.5-flash", images?: true}]}`. `images`: `true` = accepts images, `false` = text only, missing = unknown |
| `ai.start({providerId, model, instructions, input, reasoningEffort?, title?, body?, sessionId?, images?})` | Request ID string |
| `ai.imagesSupported()` | `true`/`false`; whether the host accepts `images` in `ai.start` (the development mock does). Rejects like `ai.sessions.supported()` |
| `ai.sessions.supported()` | `true`/`false`; asks the host once. Rejects, and is not cached, on anything but a confirmed yes or the old-host answer `invalid_request` "Unsupported AI command." |
| `ai.sessions.begin({providerId, model, title?, body?})` | `{sessionId}`; call from a user action while the page is visible |
| `ai.sessions.end(sessionId)` | `true`; idempotent for your own session, `not_found` for an unknown or foreign one |
| `ai.result(id)` | Pending: `{id, done: false, value: null}`; success: `{id, done: true, value: "completed text"}` |
| `ai.wait(id)` | Completed text string; only for IDs started by this page instance |
| `ai.settingsSupported()` | `true`/`false`; whether `ai.openSettings()` works on this host. `false` in browsers and older hosts; rejects like `ai.sessions.supported()` |
| `ai.openSettings()` | `true` once App² Settings → AI is shown over your app; `unsupported` on older hosts, `not_visible` while the app is not on screen |
| `ai.services.supported()` | `true`/`false`; whether the host implements `ai.services`. Older hosts use `hostSettings` and `ai.openSettings()` instead |
| `ai.services.list()` | `{services: [{id, name, kind, status, connected, enabled, models?, allowPaid?, url?}], maxCustomEndpoints}` for this app only. `status` is `connected`, `connecting`, `restoring`, `signin_required`, `unavailable` or `not_connected`. Never contains a secret |
| `ai.services.connect(providerId)` | `true` once the host's native sheet (key or endpoint) or the ChatGPT browser sign-in is shown; use `custom:new` for a new custom endpoint. Call from a user action while visible. The outcome arrives as `app2:ai:connection`; read `list()` again. From level 14 use it for ChatGPT, and `saveKey` for key providers |
| `ai.services.saveKey(providerId, {key, url?, name?})` | Level 14 (`capabilities.services >= 2`): verifies a key your app collected with the provider and stores it encrypted, then resolves `{providerId}`. `openrouter`, `gemini`, `claude`, a saved custom endpoint ID or `custom:new` (with `url`, ending in `/v1`, and optional `name`). A saved custom endpoint also accepts an empty `key` while its address is unchanged and keeps the stored one (older hosts answer `empty_key`). Errors carry `code`: `empty_key`, `invalid_url`, `too_many`, `unknown_provider`, or the provider's refusal (`authentication`, `permission`, `network`, `timeout`, `usage_limit`, `service`). `list()` adds `keyUrl`, where the user creates a key |
| `ai.services.setEnabled(providerId, enabled)`, `setModels(providerId, ids \| null)`, `disconnect(providerId)` | `true`; scoped to this app |
| `ai.services.setAllowPaid(allow)` | `true`; applies at once and the host shows no confirmation, so ask the user in your own UI first, then read `allowPaid` from `list()` |
| `ai.services.models(providerId)` | `{models: [{id, name, reasoningLevels}]}`: everything the provider offers, for a model selection UI |
| `ai.cancel(id)` | `true`; cancels and releases the request |
| `ai.acknowledge(id)` | `true`; releases a terminal result after saving or handling failure |

`title` and `body` are optional presentation text for the request's own notification (strings, at most 60 and 140 characters; control characters are removed). Omit them to get "AI request in progress". The host adds the app's name itself and the text never changes the prompt. Each running request has its own notification with Open and Cancel actions, and Cancel affects only that request. Different subapps and independent requests of one subapp may generate at the same time; track each request by its own ID. Non-string values reject with `invalid_request`.

Model lists preserve each source’s server order, with ChatGPT before OpenRouter in Combined mode. Treat IDs as provider-specific; use the returned list rather than hardcoding models. `reasoningLevels` may be empty. Omit `reasoningEffort` for the provider default; explicit efforts must come from the selected model's list. The examples' model IDs and capabilities above are illustrative.

Native command failures reject with `Error`, usually with `.code` and `.message`. A cached terminal failure from `ai.result()` may instead have `{id, done: true, error: {code, message}}` (its `value` is not response text). Handle both forms. Results created in the current page may contain additional wrapper internals; persist your own metadata, not the result object. Common failure codes include `authentication`, `permission`, `usage_limit`, `network`, `timeout`, `service`, `invalid_response`, `refused`, `response_too_large`, `incomplete`, `models`, `invalid_request`, `provider`, `request_in_progress`, `not_found`, `background_service`, `session_ended`, `session_cancelled`, `session_idle` and `session_timeout`. An unavailable browser or command timeout may reject without a code. Show `.message`, which names the cause; codes not listed here may be added. Show failures and require a deliberate new Generate action; never automatically retry inference.

**Ambiguous command timeouts:** the wrapper's command/reply wait is 30 seconds, separate from the
native inference limits below. `ai.start` or
`ai.sessions.begin` may reject without a code even though native work starts later.
Treat such an outcome as unknown, not proof that no request ran. Do not automatically retry or
start a duplicate billable generation. Explain the uncertainty and let the user review the
native ongoing notification/cancel action before a deliberate retry.

**Request limits.** Each code below has its own message, so show it as given:

| Code | When |
| --- | --- |
| `response_too_large` | The answer's text is longer than this device accepts: at least 4,194,304 UTF-16 units (larger on devices with more memory; read `maxOutputUnits` below). The size of the event stream itself is not limited. |
| `incomplete` | The provider ended the answer early, for example at the model's output-token limit; the message names the reason when the provider gives one. Partial text is never returned. |
| `timeout` | The connection could not be made in time, the service sent nothing for 45 seconds during an answer (10 minutes for OpenRouter and custom endpoints, which send the whole answer at the end), or one request ran longer than 30 minutes. A long answer that keeps arriving does not time out. |
| `invalid_response` | The service sent something that is not a valid answer (malformed events or JSON, a missing event stream, no text). Not used for size or time limits. |
| `refused` | The provider declined the request or withheld the answer on policy grounds. Sending the same request again may give the same answer: offer Retry and a way to change it, and do not resend automatically. Older hosts report `invalid_response` with a message ending in "declined this request." |
| `network` | The connection failed or broke. |

`instructions` and `input` accept at most 100,000 UTF-16 units each (`invalid_request`). The host's `capabilities` answer (the probe behind `ai.sessions.supported()`) also reports `maxOutputUnits`, the exact text limit on this device, and `idle: "visible"` (see operation sessions below).

**Images (photos, OCR).** `ai.start` accepts `images: [{mimeType, data}]`: up to 4 images, each at most 5 MiB decoded and 10 MiB together, `mimeType` one of `image/jpeg`, `image/png`, `image/webp`, and `data` plain base64 without a `data:` prefix. The host checks count, size, base64 and that the first bytes match the declared type, and fails with `invalid_request` otherwise. Hosts that predate images ignore the field and the model would answer about a photo it never saw, so the wrapper rejects a request with images on such a host with code `unsupported`; call `await ai.imagesSupported()` first and hide the feature when it is `false`. The chosen model must support vision. `ai.models` marks each model with `images`: `true` = accepts images, `false` = text only, missing = unknown (e.g. custom endpoints, some Gemini models such as Gemma). Mark or filter models in your picker accordingly, but still handle a provider error, since `true` and a missing value are not guarantees; a provider's rejection arrives as the request's error. Images cost tokens at the provider, so downscale first. Android has no system OCR; this is how a subapp reads text from a photo with the user's connected AI service. The image is sent to that service. Hosts with a system OCR also offer [on-device text recognition](#on-device-text-recognition), which needs no AI service.

```js
// <input type="file" accept="image/*" capture="environment" id="photo">
const file = document.getElementById('photo').files[0];
const bitmap = await createImageBitmap(file);
const scale = Math.min(1, 2048 / Math.max(bitmap.width, bitmap.height));
const canvas = document.createElement('canvas');
canvas.width = Math.round(bitmap.width * scale); canvas.height = Math.round(bitmap.height * scale);
canvas.getContext('2d').drawImage(bitmap, 0, 0, canvas.width, canvas.height);
const data = canvas.toDataURL('image/jpeg', 0.85).split(',')[1];
const id = await ai.start({ providerId, model,
  instructions: 'Transcribe all text in the image exactly. Output only the text.',
  input: '', images: [{ mimeType: 'image/jpeg', data }] });
const text = await ai.wait(id);
```

**Operation sessions.** A multi-request operation (dependent generations separated by web work) can hold one bounded session so the host's foreground service stays up between requests. Android does not allow starting a foreground service from the background, so an `ai.start` made after the app was backgrounded, with no service running, can fail with `background_service`. `ai.sessions.begin` starts no inference. It takes the first request's real `providerId` and `model`, applies the same request checks as `ai.start`, and must be called while the page's activity is resumed (otherwise `background_service`). Pass the returned `sessionId` to every `ai.start` of the operation. A session ends after about 90 seconds on screen without a running request, after 30 minutes, at Android's own foreground-service time limit (which can come earlier), when the user cancels from its notification, and when the page is replaced or its task closes. Cancelling, the cap and the Android limit give an unfinished request of the session a terminal error (`session_cancelled`, `session_timeout`) and never touch a completed result; the notification Cancel therefore aborts the whole operation. A page release, reload or rotation (`session_ended`) leaves a running request running, so a recreated page can poll, save and acknowledge it by ID before it begins a new session; `begin` adopts a running request of the same task and never reissues or discards it. A later `ai.start` with an ended session fails with `session_cancelled`, `session_idle`, `session_timeout` or `session_ended` before any provider call; an unknown, foreign or lost session (including after process death) is `not_found`. The host remembers one ended session per subapp. The 90-second idle window runs only while the app's screen is visible (its activity is started): while the app is in the background or the screen is off, a session without a running request does not expire for being idle; it still ends at the 30-minute cap and every other end above. Each return to the app gives a full 90 seconds again.

**JavaScript in the background.** About a minute after the app leaves the screen, the WebView stops the page's timers: `setTimeout`, `setInterval` and anything waiting on them no longer run until the app returns. Messages from the host still reach the page, and promises they resolve still run. `ai.wait` resolves from the host's completion message, so an operation whose next step follows from `ai.wait(...).then(...)` keeps going in the background. Do not put a timer (a delay, a debounce, a polling loop such as `setTimeout(() => ai.result(id), …)`) between one step's result and the next `ai.start`, or the operation pauses until the user returns. Apps with an older copy of `js/bridge.js`, whose `ai.wait` polls with a timer, need the current wrapper for this. A session without a running request keeps one ongoing notification (body "Waiting for the next step." unless `begin` supplies one). Sessions keep native inference running and let the next request start; they do not keep the page's timers running, so save results as soon as each step completes. Hosts without sessions answer `ai.sessions.supported()`'s probe with `invalid_request` "Unsupported AI command."; use unsessioned requests there, and never treat any other failure as "unsupported".

This runnable module example (placed under `js/`) saves before acknowledging:

```js
import { ai, writeFile } from './bridge.js';
export async function generateExample() {
  if (!ai.available) throw new Error('Open this app in App².');
  const { providers } = await ai.providers();
  const provider = providers.find(p => p.connected);
  if (!provider) throw new Error('Connect an AI provider in Settings → AI services.');
  const { models } = await ai.models(provider.id);
  if (!models.length) throw new Error('No models available.');
  const id = await ai.start({providerId: provider.id, model: models[0].id,
    instructions: 'Use plain language.',
    input: 'Write one short sentence explaining what a subapp is.'});
  // Persist id immediately for recovery in a production workflow.
  let text;
  try { text = await ai.wait(id); }
  catch (error) {
    await ai.acknowledge(id).catch(() => {});
    throw error;
  }
  if (!writeFile('data/example.json', {id, text}))
    throw new Error('Save failed: retain id and retry saving before acknowledgement.');
  await ai.acknowledge(id);
  return text;
}
```

The Starter Demo's `js/ai-demo.js` provides the complete recoverable workflow: `data/ai-demo.json` holds `pending` request metadata and one `latest` result containing its ID, provider, model, requested reasoning, prompt, timestamp and text. The request ID is the idempotency key. Save the JSON result first, then acknowledge, then clear pending metadata. A save failure retains the request and offers **Retry saving** without generating again. If the page is recreated or resumes, poll `ai.result(id)` for the persisted ID; `ai.wait(id)` cannot recover a prior page's ID. A missing request is interrupted; preserve any saved result and require deliberate generation. Release handled terminal failures with acknowledgement. Render generated text through `textContent`.

**Sending the user to AI setup.** When no provider is connected (or the exposed one is not), offer a button such as **Set up AI**. Where `ai.services.supported()` resolves `true`, open your own settings screen and connect from there. Otherwise, when `ai.settingsSupported()` resolves `true` (older Android hosts), call `ai.openSettings()` from the click: App² shows its Settings → AI card on top of your app. Hosts with neither get a text hint naming the App² library → Settings → AI. The call only opens the screen: it changes nothing and returns before the user has done anything, so wait for `app2:ai:connection` and rediscover providers. The Starter Demo's AI card shows the pattern.

Listen for `app2:ai:connection` with `event.detail = {providerId, connected}` and refresh provider/model discovery. `app2:ai:status` currently reports `{id, status: "running"}`; use result polling for completion/failure, rather than assuming a completion status event. Refresh/recover on `pageshow` and `visibilitychange` when visible. These events expose no account identifiers or credentials.

The native host binds requests to the exact subapp HTTPS origin and main frame and derives subapp/task ownership. Another subapp cannot retrieve, cancel or acknowledge your request. Callers cannot provide arbitrary endpoints or authentication headers. A subapp may run any number of requests at once (for example independent stages of one operation); each has its own ID to poll, save and acknowledge App² adds no request or rate limit of its own; the provider's limits apply and arrive as `usage_limit`, so pace parallel requests yourself and let the user resume after one. Requests under one operation session share its notification. Native credentials remain encrypted outside workspaces, snapshots and exports.

ChatGPT requests use native Responses streaming with `store:false`; text succeeds only after `response.completed`. OpenRouter and custom endpoints use native Chat Completions; subapps receive completed text through the same wrapper. There is no whole-request time limit below 30 minutes (see request limits above). Switching apps or opening the sign-in browser allows the active request to continue under a foreground notification. Rotation preserves the native request. A page reload releases its operation session but leaves an already-running request available; recover it using a persisted request ID. Final screen closure, deletion and swiping the owning task from Recent Apps cancel its requests; closing another task does not. Completed results remain available until acknowledgement or task closure. Process death, force-stop and reboot do not restart inference. Persisted IDs can become `not_found`. Web workflows after inference (validation and auto-save) resume when the web app runs again; the foreground service does not execute the whole web app in the background.

## Native permissions

Request notifications through the bridge and use `hasNotificationPermission()` to read the OS state. Use the exact alarm bridge below for Android special access. AI uses the configured provider and Internet access uses the host’s Android Internet permission. Bundle assets locally if your app must work offline.

Use `host.capabilities()` from `js/bridge.js` to detect the bridge features available to the page instead of comparing host levels. Both platforms share one bridge contract and level.

| `host.capabilities()` | Android App² | Android chimera, GitHub | Android chimera, store | iOS chimera |
| --- | --- | --- | --- | --- |
| `storage` | yes | yes | yes | yes |
| `notifications` | yes | yes | yes | yes |
| `exactAlarms` | yes | yes | yes | yes (always allowed, nothing to open) |
| `inexactAlarms` | yes (level 17) | yes | yes | yes (delivery is exact) |
| `updates` | yes | yes | no | no |
| `speech`, `translation`, `share`, `saveAs` | yes | yes | yes | yes |

AI and host settings are not listed: check `ai.available` (the channel exists, not that an account is connected; iOS chimeras have it only with OpenRouter or a custom endpoint declared) and `hostSettings.available`. These rows describe current WebViews; feature-detect anyway. On iOS the only OS permission is notification authorization, requested by `notifications.requestPermission()`. Adding an AI service is the user's consent to send it content, so there is no consent prompt. Turning the service off or removing it (`ai.services.setEnabled()` or `disconnect()`) withdraws it, so an app using AI must offer at least removal.

## Becoming a chimera

A chimera packages one web app with its own native identity and the App² runtime. Its `chimera.json` supplies build configuration. The GitHub build updates itself, while store builds receive updates through the store. Test the same packaged web assets in App² Stable before shipping the chimera.

## Scheduled notifications

Import `scheduleNotification`, `cancelScheduledNotification`, `canScheduleWhileClosed`,
`canScheduleExactly` and `requestExactNotificationPermission` from `js/bridge.js`. The wrapper
accepts a numeric epoch-millisecond timestamp and converts it to the native string argument:

```js
import {scheduleNotification} from './bridge.js';
const scheduled = scheduleNotification(42, Date.now() + 60_000, 'Reminder', 'Your reminder');
if (!scheduled) { /* Keep the user's reminder and explain the missing permission/access. */ }
```

Native `AndroidStorage.scheduleNotification` requires the timestamp **as a string**. Reusing a
32-bit integer ID replaces its existing alarm; do not use `Date.now()` as the ID. Use
`cancelScheduledNotification(id)` to remove it.

Notification permission is the OS permission of the host app. Re-check `hasNotificationPermission()` on window `focus` and when `visibilitychange` becomes
visible after requesting permission or opening Settings.

Since host level 17 scheduling needs no special access: without it Android delivers approximately, never early
but up to an hour late for a time hours ahead (a shorter delay for a time minutes ahead), and later still
under battery restrictions. A reminder that tolerates that should ask for nothing. An app whose notification is wrong when it is late (an alarm, a timer, a shift ending) asks for exact
access: on Android 12 and later, check `canScheduleExactly()` (native `canScheduleExactNotifications()`), offer
`requestExactNotificationPermission()` from a user action when access is missing, and schedule only once it is
granted if an approximate time would be useless. That method opens Android's Alarms & reminders settings;
`true` means access was already available or the screen opened, not that it was granted. Re-check on
`focus`/visible `visibilitychange` after returning. Android 8 through 11 schedule exactly without access.

Hosts below level 17 return `false` and schedule nothing while exact access is missing. To support them,
show the access request when `host.capabilities().inexactAlarms` is false and `canScheduleExactly()` is false.

A standalone app declares exact access only when its `chimera.json` sets `android.exactAlarms` to `request`
(the user grants it) or `automatic` (granted at install; Google Play allows this only for alarm, timer and
calendar apps). Otherwise `requestExactNotificationPermission()` returns `false` on Android 12 and later.

The host preserves pending reminders across reboot and app replacement, and re-arms them as exact when exact
access is granted. Notification permission is separate and is checked again when a reminder fires.
Force-stopping App² prevents delivery until it is opened again. A browser preview has no background scheduler and can only use a timer while
the page remains open.

### Notification appearance

The host adds the app's identity; a page sends only title and text. In App², a subapp's notifications carry
its name. For the status bar, list a one-colour icon with `"purpose": "monochrome"`:

```json
"icons": [
  { "src": "icon.png", "sizes": "512x512", "type": "image/png" },
  { "src": "icon-notification.png", "sizes": "96x96", "type": "image/png", "purpose": "monochrome" }
]
```

Draw it as an opaque shape on a transparent background (96×96 PNG). Android uses only the transparency, so
an image without any is ignored and a bell is shown. `theme_color` tints the notification where Android
allows it. Newer Android versions show App²'s launcher icon in the header and the subapp's name beside it. Level 17; iOS shows the app's own icon.


## Starter Demo browser development

The Starter Demo includes `dev_server.py`. From the repository, run:

```sh
python3 app/src/main/assets/starter_template/dev_server.py
# Optional deterministic AI simulation, without credentials or ChatGPT usage:
python3 app/src/main/assets/starter_template/dev_server.py --mock-ai
```

Open `http://localhost:8888`. A positional port is also accepted, e.g. `dev_server.py 9000 --mock-ai`.
For an exported workspace, run `python3 dev_server.py` inside that workspace. The server always
serves the script's directory and binds only to localhost. Use Python 3.9 or newer, with no dependencies.

Browser file operations read/write actual workspace files, including JPEG photos; development
preferences live in `data/dev-preferences.json`. Use a disposable workspace copy for tests because
notes, photos and AI results change files on disk. The bridge probes `/__bridge/info` once; ordinary
static previews retain localStorage. After selecting the server, failed writes return false and
failed reads throw; they never silently fall back to localStorage.

`--mock-ai` enables a visibly labelled development mock and one offline model. Generate returns
fixed text after 1.5 seconds. Requests survive browser reloads while the server runs and occupy
one slot until cancellation or acknowledgement. Restarting the server loses requests; persisted
IDs then return `not_found`. No external requests are made. Mock requests do not reproduce native
task closure or background service behavior. Notifications keep browser behavior; Android
permissions, exact alarms, WebView insets and real AI must be tested on Android.

## Native GitHub subapp updates

Share & Package App is export-only. ZIP installation is available in the library
and creates a separate app. Existing apps update through native Update app,
following public GitHub package metadata in `manifest.json.app2Update`. The host
pins downloads to one commit, reviews managed changes/local edits and requires
confirmation. Managed files update; seeds copy only when absent; all unowned files
remain. `data/` can contain managed shipped definitions as well as user records,
so declare ownership explicitly. Domain records and preferences must be seeds,
never managed replacements. Publisher app identity differs from installed App² ID.

The wrapper exports `updates.available`, `updates.status()`, and `updates.open()` (Promise resolving
true when native review opens). `await updates.status()` returns `{supported: true, version, availableVersion, hostAvailableVersion, autoCheck, linked, source}` on level 12+ App² hosts (or `null` when unavailable or on older hosts before level 12). Browsers and Chimera iOS builds report `updates.available === false`; Chimera Android builds report `true` and review their own content and APK updates. The owning HTTPS
origin and main frame are required; web callers cannot supply endpoints or install
silently. From level 14 (`status().review === true`) the app can draw the whole update flow itself:
`updates.drawUpdates()` hides App²'s update banner over the app for this page load, `updates.review()` checks the
source and resolves `{status: 'available', token, version, installedVersion?, direction, goesBack, source,
releaseNotes, commits?, otherRepository?, identityChange?, files: {added, changed, removed}, editedFiles, permissions,
autoCheck}`, `{status: 'up_to_date', version}` or `{status: 'not_linked'}`. Show the warnings yourself (`goesBack`,
`identityChange`, `editedFiles`; Chimera Android builds also allow a changed publisher and report it the same way, then follow the new source after the install), then `updates.install(token)` downloads, keeps a recovery snapshot and replaces the
files; `app2:update-progress` events on `window` report `{phase: 'download' | 'install', fraction}`. The page reloads
when the files are replaced, usually before `install` resolves, so mark the attempt in `localStorage` and read
`updates.result()` after the reload: `{updated, version}`, `{error: {code, message}}` or `{none: true}`, once. The
outcome is held in memory; after a restart compare `status().version` with the version you installed. Installing the
app package restarts the app, so install the files first and keep what is still to come in `localStorage`.
`js/updates.js` is a complete sheet and banner that does all of this; copy it with its `.update-*` styles and add it
to `files` and `managedFiles`.
`updates.hostReview()` describes App²'s own update (`{available: false, installed}` or `{available: true, version,
devBuild?, installed, size?, notes: [{heading, text}]}`), `updates.installHost()` downloads it and opens Android's
installer, and `updates.setAutoCheck(enabled)` changes the automatic checks. Errors carry `code`: `needs_host`,
`offline`, `rate_limited`, `repository_not_found`, `branch_not_found`, `not_linked`, `ai_active`, `busy`, `changed`,
`expired`, `download_failed`, `install_failed`, `no_package`, `no_installer` or `failed`. Native review dialogs dispatch `app2:updates` on `window` when closed; when a user opts into automatic checks in App² Settings or update review dialogs, App² checks at most once every 12 hours when opening a subapp for both subapp updates and App² host releases. Finish/save/acknowledge or cancel AI requests before updating. Native update state,
full binary backups and recovery journals live beside the workspace; ordinary history is not
a full backup.

Add publisher metadata alongside your manifest's top-level `version`, for example:

```json
{
  "version": "1.0.0",
  "app2Update": {
    "appId": "org.example.myapp",
    "minimumHostVersionCode": 12,
    "github": {"owner": "your-user", "repository": "my-subapp", "branch": "main"},
    "managedFiles": ["index.html", "manifest.json", "css/style.css", "js/app.js", "js/bridge.js"],
    "seedFiles": []
  }
}
```

This is a fragment to merge into your manifest, not a replacement for its name, main or other
metadata. Keep the publisher `appId` stable: 3–128 characters, starting with an ASCII letter/digit,
then ASCII letters/digits, dots, underscores or hyphens. Use your real public GitHub source and
shipped file paths. Top-level `version` must be nonempty and at most 100 characters.

Despite its historical name, `minimumHostVersionCode` is a **host compatibility level**, not
Android's APK version code or a semantic release version. The current source supports level 17 (level 17 adds scheduling without exact-alarm access, `canScheduleInexactNotifications()` and subapp notification icons; level 16 adds `showTimerNotification()` and `takeTimerStop()`; level 15 adds `readClipboardText()`; level 14 adds the bridged backup calls, `ai.services.saveKey()`, `hostSettings.permissionState()` and `setPermission()`, and the bridged update review: `updates.review()`, `install()`, `result()`, `hostReview()`, `installHost()`, `setAutoCheck()` and `drawUpdates()`);
set the minimum needed by the app, and still feature-detect optional channels. Do not copy an
APK's versionCode into this field.

`managedFiles` must include `index.html` and `manifest.json`; managed and seed paths together
are limited to 256 unique files, with no overlap or file/child-path conflicts. Paths are relative,
at most 240 characters, with no backslashes, control characters, `.`/`..`, hidden segments or
colons. `app.log` cannot be owned. Seeds copy only when absent; managed files can be replaced.
Put user records/settings in seeds or leave them unowned, never in managed replacements.

Optionally add release notes, which the update review shows under **What's new** instead of
commit subjects:

```json
"whatsNew": {
  "1.1.0": ["Export your records as CSV", "Faster start"],
  "1.0.0": ["First release"]
}
```

Keys are versions and values are short plain-text lines (no Markdown or links), newest version
first. Add an entry for each published version and never remove old ones. Per version: at most
20 lines and 500 characters in total; version keys at most 100 characters. The review shows the
versions newer than the installed one up to the offered one; when the offered version has no
entry, it lists commit subjects. A malformed entry is ignored and never blocks an update.

For publishing, comparison, recovery and versioning details, read the host repository's
[`docs/SUBAPP_UPDATES.md`](https://github.com/javiercmh/appapp/blob/dev/docs/SUBAPP_UPDATES.md).
That document is not bundled inside every subapp workspace.


## Text to Speech

Import `speech` from `js/bridge.js`. `speech.available` reports a supported native channel,
not engine readiness. Browser previews reject calls with `unavailable`.

- `await speech.voices()` returns `{voices: [{id, name, language, requiresNetwork}]}` from
  Android's configured TTS engine. Discover voice IDs; do not hardcode them. Online voices
  may transmit text through the configured engine and require connectivity.
- `await speech.speak({text, language, voiceId?, rate?, pitch?})` requires a BCP 47 language
  such as `fr-FR`, `de-DE`, or `ja-JP`. No language detection is performed. An explicit voice
  must match the requested language and script. Regional fallback within that language is allowed.
  Rate and pitch default to 1 and accept finite values from 0.5 to 2. Subapps own their playback controls.
- The speak Promise resolves with `{status: "completed"}` after playback or
  `{status: "cancelled"}` after replacement/Stop. New playback replaces previous playback.
- `await speech.capabilities()` returns `{features: [...]}` listing optional speak options the host
  honours (`rate`, `pitch`). Older hosts reject it with `invalid_request`.
- `await speech.stop()` resolves to `true`, including when idle.
- Errors reject with `.code` and `.message`: `unavailable`, `invalid_request`, `language`,
  `missing_data`, `voice`, `network`, `synthesis`, `cancelled`, or command `timeout`.
  Missing data must be installed through Android TTS settings; do not retry automatically.
  Empty text and text beyond Android's engine input limit are rejected.

Subapps provide their own pronunciation buttons using `speech.speak({text, language})`.
App² does not add a Speak action to Android’s text selection menu.
The starter demo implements its own web Speaking/Stop bar. App² supplies no playback bar. Speech stops on backgrounding, page reload,
navigation, workspace replacement, or closure; it is not persisted or resumed.
The channel accepts only the owning subapp HTTPS origin and main frame. No AI account is needed.
Store any subapp voice preferences in plain JSON under `data/`. The Starter Demo includes
`js/speech-demo.js`; existing apps adopt the speech API explicitly.


### Pronunciation example

Use this in a JavaScript module under `js/`:

```js
import { speech } from './bridge.js';
if (!speech.available) throw new Error('Open this app in App² to hear pronunciation.');
try {
  const result = await speech.speak({text: 'Bonjour', language: 'fr-FR', rate: 0.8});
  // result.status is "completed" or "cancelled".
} catch (error) {
  // Show error.message; require a deliberate retry.
  console.error(error.code, error.message);
}
```

Existing workspaces are not rewritten; adopt the current wrapper explicitly to add speech buttons.


## Device Translation

Import `translation` from `js/bridge.js`. These methods return Promises:

- `await translation.availability()` returns `{available: true}` only when Android 10/API 29
  or later has an installed activity that handles `Intent.ACTION_TRANSLATE`.
- `await translation.open({text})` opens the default handler, or Android's resolver when a
  handler must be selected, and resolves to `{opened: true}` after launching it.
  It does not return translated text or confirm translation completion.

Supply canonical selected text from the subapp's own selection model. Text is forwarded unchanged;
blank text and text longer than 100000 JavaScript UTF-16 code units are rejected. Android's standard
translation intent only accepts text (`Intent.EXTRA_TEXT`): it has no source or target language
parameters. The receiving app controls language detection, target language, and translation UI.
No contextual menu action is added by App². Call `open` only after a deliberate user action.
Opening translation sends the supplied text to the selected external application.

The channel is restricted to the owning subapp HTTPS origin and main frame, and requires a
foreground app. Browser previews and unsupported hosts report `{available: false}` from
`availability()`; `open()` rejects with `unavailable`. Native failures reject with `.code` and
`.message`: `invalid_request` or `unavailable`; the wrapper may also reject with `timeout`.
Handle errors and require deliberate retry. Availability can change between checking and opening.

```js
import { translation } from './bridge.js';
translateButton.hidden = !(await translation.availability()).available;
translateButton.addEventListener('click', async () => {
  try {
    await translation.open({text: canonicalSelectedText});
  } catch (error) {
    status.textContent = error.message;
  }
});
```

Existing workspaces must explicitly adopt the updated `js/bridge.js` to use this API.

## On-device text recognition

Optional. Import `textRecognition` from `js/bridge.js`. It reads printed text in a photo with the
platform's own OCR, on the device: no AI service, no network, no permission dialog, and the image
never leaves the device. App² on Android does not provide it (Android has no system OCR; use
[images in AI requests](#subapp-ai-guide) there). The standalone iOS host (Chimera) provides it
with Apple's Vision framework. Feature-detect it and keep a fallback.

- `await textRecognition.availability()` returns `{available: true, languages: [...]}` on a host
  that provides it, with the BCP 47 languages it can read; otherwise `{available: false}`.
- `await textRecognition.recognize({image: {mimeType, data}, languages})` reads one image.
  `mimeType` is `image/jpeg`, `image/png` or `image/webp`, `data` plain base64 without a `data:`
  prefix, at most 5 MiB decoded, checked like AI images. `languages` is optional: BCP 47 hints in
  priority order; without it the host detects the language. Unsupported hints are ignored.
  It resolves to `{width, height, lines: [{text, confidence, box: {x, y, width, height}}]}`:
  the image size in pixels after orientation, and the recognized lines in the host's reading
  order, each with a confidence from 0 to 1 and a box in fractions of the image (origin at the
  top left). An image without text gives `lines: []`.

The result is raw lines, not paragraphs: joining lines, hyphenation and columns are the subapp's
job. Recognition quality varies by script and layout; vertical text and handwriting may be read
poorly. Let the learner check the text. Requests cannot be cancelled; ignore a result you no
longer want. Failures reject with `.code` and `.message`: `invalid_request` (bad image or
options), `too_large`, `unavailable`, or `recognition` (the OCR failed); the wrapper may also
reject with `timeout` after 60 seconds. The channel is restricted to the owning origin's main frame.

```js
import { textRecognition } from './bridge.js';
photoButton.hidden = !(await textRecognition.availability()).available;
const { lines } = await textRecognition.recognize({image: {mimeType: 'image/jpeg', data: base64}});
textArea.value = lines.map(line => line.text).join('\n');
```

Existing workspaces must explicitly adopt the updated `js/bridge.js` to use this API.

## Text Selection Menu

Import `selectionMenu` from `js/bridge.js`. `selectionMenu.available` reports a host that supports it.

- `selectionMenu.setSuppressed(true)` hides Android's floating selection menu (Copy, Select all,
  Share…) for the current page load and returns `true` when the host applied it. `false` restores it.
- Selection handles, `selectionchange` and `getSelection()` keep working. The subapp must provide
  its own actions, including Copy. The setting resets on reload or navigation: call it at startup.
- Browser previews and older hosts return `false`; keep the subapp's own selection UI visible
  in that case.



## Timer notifications

For a running timer, import `timerNotification` from `js/bridge.js` (Android, host level 16; hide the
feature's notification parts when `timerNotification.available` is false).
`timerNotification.show(id, sinceMillis, untilMillis, title, stopLabel)` posts a silent ongoing
notification whose clock counts up from `sinceMillis`, with one button that stops it without opening
the app. Showing the same `id` again updates it; `untilMillis` removes it at that time (`null` for
never). Tapping the notification opens the subapp. Cancel it with `cancelNotification(id)`.
The page is not told when the button is tapped: call `timerNotification.takeStop(id)` on load, on
`visibilitychange` and while the timer is on screen. It returns the tap's time in epoch milliseconds
once, or `null`. It needs notification permission, and Android 14+ lets the user swipe it away.

## Reading the clipboard

App² WebViews refuse `navigator.clipboard.readText()`, so a paste button needs the host (level 15).
Import `clipboard` from `js/bridge.js`: `await clipboard.readText()`, from a user action, resolves the
clipboard's plain text (`''` when there is none) and rejects with `code` `unavailable` or `too_large`
(over 1,000,000 characters). It wraps `window.AndroidStorage.readClipboardText()`, which returns JSON
`{"text": …}` or `{"error": …}`; elsewhere it uses the browser's clipboard API. Android gives the
clipboard only to the focused app (10+) and may tell the user about the read (12+). `clipboard.available`
is false where neither works (older hosts on Android): leave the button out. Keep long-press
Paste working in your text boxes as the fallback for older hosts.

## Workspace operation guarantees

### Page lifetime and Android Back

Subapp pages reload on activity recreation, renderer recovery, and workspace replacement.
Rotation resizes the existing page. In-memory state and pending JavaScript
promises are not durable. Persist drafts and operation IDs in `data/`, restore the UI on startup,
and distinguish recovering an existing native operation from starting a new one. A selected file
from `<input type="file">` is not retained across a page reload: let the user choose it again.
Save as has separate activity-owned completion rules described below.

Standalone Android Back navigates WebView history, then closes the task if there is no history.
When a transient screen or overlay should consume Back, use `history.pushState` and handle
`popstate` to restore the previous UI; do not assume a document keydown listener intercepts the
native Back action. Avoid unnecessary history entries for actions that are not navigation.

### Workspace transactions

Native text and binary file replacements are atomic: a failed write keeps the previous file. Paths use the same validator in the asset server and bridge. Temporary names starting with `.app2-write-` are reserved. Existing size limits and public return values are unchanged.

During native save, restore, backup capture, or update operations, the affected document's file calls can return their existing failure values. Keep unsaved content and offer deliberate retry. Operations replacing the workspace (restore, reset, publisher update or deletion) invalidate the old document; remaining sessions reload when resumed. Single-file saves, snapshots and backups reserve the workspace without forcing a page reload. An earlier document cannot write into a replacement workspace. Do not automatically repeat inference.

Text version history covers known UTF-8 text formats only. Binary and unknown files, and files with a text extension that are not valid UTF-8, remain untouched on text-history restore; use ZIP export or full-library backup for all workspace files.

Apps have broad web networking. Known local/private host names and literal IP addresses are filtered, but this is not complete isolation against DNS, redirect, or other networking paths. Do not treat the host's filter as a complete network sandbox.

## Sharing

Import `share` from `js/bridge.js`. `share.available` reports whether `window.AppShare`
exists. `await share.availability()` returns `{available: true, file: true}` on a supported
host, or `{available: false, file: false}` in a browser or older host.

- `await share.text({text, title?})` opens Android's Sharesheet with `text/plain` text.
  Text must be nonempty and at most 100,000 UTF-16 units. The optional title (at most
  200 UTF-16 units) is sent as the subject and chooser title; Android controls its display.
- `await share.file({name, mimeType, content})` shares UTF-8 text as a temporary file,
  capped at 10 MiB of encoded bytes. Empty content is allowed. Supported MIME types
  are `text/plain`, `application/json`, `text/markdown`, and `text/csv`; the host forces
  `.txt`, `.json`, `.md`, and `.csv` respectively. Names are sanitized to ASCII letters,
  digits, dots, underscores, and hyphens and capped at 120 characters, without path separators.

Both operations resolve `{launched: true}` when the chooser launches. This does not
confirm target selection, delivery, or completion; dismissal produces no cancellation event.
The user chooses the external recipient, which can read the supplied text or file. No
separate App² capability grant is required. Shared files are outside the workspace and
backups, remain available after dismissal, and are swept after 24 hours on startup or
subsequent use. Android may evict cache files earlier.

Errors carry `error.code`: `unavailable`, `invalid_arguments`, `too_large`, `busy`,
`not_foreground`, or `failed`. The wrapper can also report `timeout`. Every command,
including `availability()`, requires an active foreground page with no workspace
reservation: while the app is not resumed it rejects with `not_foreground`, and while a
save, restore, backup, or update holds the workspace it rejects with `busy`. Such a
rejection says nothing about host support; use `share.available` for that, and retry
later. Only one file preparation or share chooser may occupy an activity; backgrounding
and rotation do not release an outstanding chooser. Retry after returning to the app.
A message larger than the host limit (sized for a maximal file with every character
escaped) is refused with `too_large`, and too many messages still being read are refused
with `busy`.

Browser previews have `share.available === false`; text/file calls reject with `unavailable`
and `share.availability()` resolves `{available: false, file: false}`. Provide an
explicit Copy action or browser-specific fallback when appropriate. Opening a fallback is not
proof that Android sharing is supported.

The raw owning-main-frame channel is `window.AppShare`. Send JSON strings through
`postMessage({id, action, options})` after JSON serialization, with a string ID of 1–100
UTF-16 units and action `availability`, `text`, or `file`. Replies are JSON strings
`{id, value}` or `{id, error: {code, message}}`. The channel is absent on foreign origins
and unsupported WebViews; same-origin child frames cannot issue commands. A document
change or session disposal invalidates pending preparation and replies.

## Save as

Import `save` from `js/bridge.js`. `save.available` reports whether `window.AppSave` exists;
`await save.availability()` returns `{available: true, file: true}` on a supported host.

- `await save.text({name, mimeType, content})` saves UTF-8 text (at most 10 MiB). `mimeType` is
  `text/plain`, `application/json`, `text/markdown`, `text/csv` or `text/html`; the host forces the
  matching extension.
- `await save.file({path, name?, mimeType?})` saves one workspace file, text or binary, of at most
  64 MiB. The host reads it natively, so no bytes pass through JSON. To save generated binary data,
  write it first with `writeFileBase64` (at most 6 MiB) and then save that path. `mimeType` defaults
  to the type implied by the path, else `application/octet-stream`. `name` defaults to the file name
  of `path`; names are reduced to a safe basename (ASCII letters, digits, dots, underscores,
  hyphens, at most 120 characters) and keep their extension. Spaces and accents become `_`.
  The native MIME lookup does not recognize every extension: pass `mimeType` explicitly for
  CSV, PDF, ZIP and other types outside the host's documented asset MIME list.

Android's create-document picker opens and the user chooses the destination. The promise resolves
`{saved: true, name}` only after the bytes were written and the destination closed without error, or
`{saved: false, cancelled: true}` when the picker was dismissed. Cancellation is not an error.
Errors carry `error.code`: `unavailable`, `invalid_arguments`, `too_large`, `not_found`, `busy`,
`not_foreground`, `write_failed` or `failed`. Every Save command, including `availability()`,
requires a foreground page with no workspace reservation; a temporary refusal does not mean the
host lacks the channel. Only one picker may be open per screen. There is no wrapper timeout, because the
picker is user-paced.

The host snapshots the bytes before the picker opens, from a file validated under the workspace
lock, so later edits do not change what is saved. Rotating the screen while the picker is open
still completes the write, but the reloaded page receives no reply: after a reload treat the
outcome of an earlier call as unknown. The picker creates the destination document before the write,
so a failed write can leave an empty document that App² cannot safely remove. If the process dies
during a write, the outcome is unknown: the staged copy is discarded at the next start and the write
is never retried or repeated to an earlier destination. Staging lives in the cache outside the
workspace and is removed after the write, on cancellation, on app deletion, and after one hour.
A destination chosen more than an hour after the picker opened is not written, and the call fails
with `write_failed`.
No capability grant is needed: the picker is the user's decision.

In browser previews, `save.available` is false, `save.availability()` resolves
`{available: false, file: false}`, and `save.text/file` reject with `unavailable`; the
supplied development server does not emulate native Save as. An ordinary browser may use its own
Blob/`download` export fallback. App² does not implement WebView downloads (`<a download>` or
Blob-download handling), so do not use that browser fallback as the Android export path.
Feature-detect and show an unavailable state on an older Android host instead.

The raw owning-main-frame channel is `window.AppSave`; send `{id, action, options}` with action
`availability`, `text` or `file`, and receive `{id, value}` or `{id, error: {code, message}}`.

## Choosing a file from the phone

This is **Open / Import inside the subapp**: the user taps its button and chooses a phone file.
It does not receive Android Sharesheet deliveries, need a manifest opt-in, or use an
`AppIncoming` channel. File input support already exists in App²; it does not depend on `AppSave`.

To let the user load a file (for example a previously exported story JSON), use a standard HTML
file input. App² serves it with Android's document picker; there is no App² API for this and
nothing to grant. The page reads the chosen file itself and decides what to keep.

```html
<button id="open-file" type="button">Open story…</button>
<input id="file-input" type="file" accept="application/json,.json" hidden>
```

```js
// This example is a root-level script; put these handlers in your app's normal UI layer.
// Implement validateImportedRecord, persistAsNewRecord and showError in your app.
const input = document.getElementById('file-input');
document.getElementById('open-file').addEventListener('click', () => {
  input.value = '';          // choosing the same file again must fire `change`
  input.click();             // must run inside the click: a tap is required to open the picker
});
input.addEventListener('change', async () => {
  const file = input.files && input.files[0];
  if (!file) return;         // cancelled: no file, nothing to do (some pickers fire no event at all)
  try {
    if (file.size > 8 * 1024 * 1024) throw new Error('Choose a file smaller than 8 MiB.');
    const text = await file.text();          // UTF-8 text; use file.arrayBuffer() for binary data
    const candidate = JSON.parse(text);
    const record = validateImportedRecord(candidate); // app-provided schema/version validation
    await persistAsNewRecord(record);        // app-provided save; reject/throw if it fails
  } catch (error) {
    showError(error);        // unreadable or invalid file: keep the previous data untouched
  }
});
```

- Open the picker from a user gesture (`click`/tap). A programmatic `input.click()` outside a
  gesture is ignored by Android.
- Cancelling the picker leaves `input.files` empty and may fire only a `cancel` event, or none;
  leave the app's state unchanged and do not show an error.
- `accept` is a hint to the picker, not a guarantee. The host combines filters into one Android
  MIME type; `application/json,.json` can become `application/*`, showing other application files.
  Check `file.size` against your app's import
  limit before reading, then validate the JSON schema/version and all fields your app will use.
  The example's validation and persistence functions are application hooks, not host APIs.
  Its 8 MiB file limit is an example app policy; adjust it within your persistence limits.
- Implement export/import as a round trip using your app's existing export format. Preserve
  supported data and generate new local identities when adding an imported copy; do not silently
  replace an existing record. Follow the app's normal persistence path and report success only
  after it saves. Cancellation, invalid input and failed saves must leave existing data intact.
- Render imported text as text, never as executable HTML or JavaScript.
- Nothing is written to the workspace by choosing a file. Persist what you need with `writeFile`
  (text, at most 16 MiB) or `writeFileBase64` (binary, at most 6 MiB) into `data/`, so it is
  included in exports and backups. Supported UTF-8 text files also participate in snapshots.
- `multiple` is supported: `input.files` then holds every chosen file.

### Credentials stay with App²

Keys are stored encrypted by App², for your app only, and never returned. From level 14 your app draws the key form
and passes the key once to `ai.services.saveKey()`; keep it only in the form field, clear it after saving, never write
it to files, logs or preferences, and send it nowhere else. On older hosts `ai.services.connect()` opens App²'s native
sheet instead. Changing a saved custom endpoint's address requires the key again. Draw everything else (list, toggles,
model selection, disconnect) in your own UI. Notification permission prompts use the notification calls of the
native storage bridge (`hasNotificationPermission`, `requestNotificationPermission`, `openNotificationSettings`);
the Android permission belongs to App² and applies to all its apps, so say so in your copy.
