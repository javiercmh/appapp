# Subapp updates and phone delivery

Share & Package App exports selected files or opens Android sharing. It cannot
import a ZIP into an existing workspace. Library → Import → ZIP installs another
app. Library app menu → Update app and a subapp's
`updates.open()` all open the same native GitHub review.

## Publisher contract

A public repository's root `manifest.json` must declare:

```json
{
  "version": "1.1.0",
  "app2Update": {
    "appId": "com.example.myapp",
    "minimumHostVersionCode": 4,
    "github": { "owner": "owner", "repository": "repo" },
    "managedFiles": ["index.html", "manifest.json", "css/style.css", "js/app.js", "js/bridge.js", "data/definitions.json"],
    "seedFiles": ["data/records.json", "data/settings.json"],
    "seedDefaults": { "data/records.json": [], "data/settings.json": {} },
    "whatsNew": {
      "1.1.0": ["Export your records as CSV", "Faster start"],
      "1.0.0": ["First release"]
    }
  }
}
```

`whatsNew` is optional: the publisher's release notes, shown under **What's new** in
the update review instead of commit subjects. Keys are versions, values are lists of
short plain-text lines (no Markdown or links), newest version first. Keep one entry
per published version and never remove old ones, so the field is the full history.
Limits per version: at most 20 non-empty lines and 500 characters in total (the
Google Play and F-Droid limit); version keys at most 100 characters. A version that
breaks a limit is ignored, and a field that isn't an object is ignored entirely;
neither fails the update. Older App² versions ignore the field, so it needs no higher
`minimumHostVersionCode`.

`minimumHostVersionCode` is a wire-format name kept for compatibility; its value is
a **host compatibility level**, not an APK version code. The host compares it with
`HostCompatibility.LEVEL` (currently `17`, a constant of the `:runtime` module and
therefore identical in release, Dev and debug builds). The check is strict:
a package requiring a higher level than the host supports (for example `18` on a
level-`17` host) is rejected after reading the manifest, before downloading package assets, with a message naming
both levels and advising the user to update App². Packages requiring a lower or equal
level (LingoMage's `4`) install. Dev builds use the run number as `versionCode`, so
that counter no longer affects update compatibility. Raise the level only when the
update contract or bridge gains behavior that publishers can require; releases and
Dev builds do not change it.

The `github` block suggests the source when an app is first linked. Its optional
`branch` defaults to `main`; leave it out, because the branch belongs to each
installation (App² builds before Dev build 11 still require it, so keep it on a
release branch until phones have a newer App²). After that the
user's chosen source decides where updates come from. Tapping Update on a linked
app checks its source right away. When nothing is new, a status sheet shows the app,
**✓ Up to date**, its version and the check time. App² follows the publisher's `main`: a
source on `dev` is read as `main`, and the source dialog rejects `dev`; other branches and
pinned commits are kept. App² Dev follows whichever branch is chosen, including `main`, and
new links start on `dev`. The sheet shows **Updates come from** with the repository and
branch and **Change**, plus **Back to the publisher's source** when it differs from the
publisher's `main` (App²) or `dev` (App² Dev). **Change source** on a review or a failed check
edits the repository (`owner/repository`, a github.com URL also works) and branch (type it,
or tap the arrow to pick from the repository's branches on GitHub). The downloaded
manifest's `github` block does not have to match the chosen source; a dev branch can keep
the main branch's manifest. A new source is saved only when an update from it is installed,
and a source change is shown as a warning that needs **Update anyway**.

Publisher IDs are independent of App²'s stable installed subapp IDs. The host
resolves the branch to a commit and downloads only declared files at that commit,
after the review (see below).
It records commit, source and managed hashes beside the workspace. Private repos,
repository subfolders and automatic data migrations are not supported in v1.
The repository must be anonymously readable from the phone; SSH access on the
development computer alone does not grant phone access. Every package must manage `index.html` and `manifest.json`. File paths must be
relative, unique, without hidden components or traversal, and cannot overlap as
files/directories. Update limits: 256 files, 8 MiB per asset, 256 KiB manifest and 32 MiB
per download. The host rejects redirects. A changed publisher ID or source is shown in the review dialog as a warning and applies only after the user chooses Update anyway; the warning names the permissions the new code will inherit. Library ZIP installation
also rejects traversal, duplicate paths, missing root index.html and archives over
1024 entries, 8 MiB per file or 32 MiB expanded total.

Managed files are replaced; previously managed files omitted from the new package
are removed (unless reclassified as seeds). Seed files are copied only when
absent. All other files are preserved. Ownership is explicit: `data/` alone does
not imply user ownership. Lingomage's stories/settings are seeds; its learning
profiles are managed shipped definitions. New managed paths can replace existing
files only after native review; never declare a user's domain records managed.
App authors must maintain saved-record compatibility and bump readable versions.
Actual changes are identified by commit and hashes.

Older installs require explicit linking to a repository and confirmation of the
publisher ID. Locally edited/missing code is listed before replacement. Do not
use display names to identify an update target. Updates cannot run with unfinished
or unacknowledged AI requests. Save/acknowledge or cancel them first.

## Android Back and LingoMage

Standalone subapp tasks send Android Back through WebView history when an entry is
available; the app's `popstate` handler can then close an in-app reader and return
to its shelf. With no WebView history, Back exits the task normally. LingoMage
keeps its existing history and `popstate` behavior, and release `1.2.7` must set
`app2Update.minimumHostVersionCode` to `8`, a compatibility level introduced with
App² `1.5.1` (the current host supports level `17`).

## Recovery

The host pauses live subapp screens, serializes bridge file operations, verifies a
binary-inclusive full workspace backup, builds a candidate preserving unowned
files, then swaps directories with a synced recovery journal. Startup recovery
restores the full pre-install workspace and metadata after an incomplete swap.
The backup is `files/subapps/<id>/update-backup/`, outside the web workspace and
ordinary workspace ZIP exports. It retains only the most recent recovery point;
ordinary History remains independent and is not a complete binary backup.

GitHub updates save the workspace before and after installation in **Backup & Restore → Versions**.
Use **Save current version** to capture a text snapshot at any time. Restore earlier
versions from the same dialog. If publisher content matches the
last installed update, it reports **✓ Up to date** with no Update action, even
when local edits differ or unrelated repository commits exist. Restoring also saves the current
workspace first. By default, restore rolls back captured app files identified by
the manifest or installed publisher metadata. Personal files, including files in
`data/`, publisher seed files, and undeclared files, stay as they are. Select
**Also restore personal files** to roll back personal files that the selected
version can capture. Binary files and runtime logs stay untouched in either mode. Installed publisher metadata remains the last GitHub update,
so restored code is reported as local changes during the next update review.

## Branches and releases

Subapps such as LingoMage follow App²'s branch model (`dev` for work, `main` for releases; see `AGENTS.md`). Installed apps follow `main`, so a
publisher release bumps `version` in `manifest.json` on `dev` and then fast-forwards
`main`. Leave `app2Update.github.branch` out (it defaults to `main`); dev branches
already do. Before a release fast-forwards a manifest without it to `main`, make sure
an App² release that accepts it (Dev build 11 or later) is out. To try unreleased work on a phone, use App² Dev, which starts on `dev` and can follow any branch; App² follows `main`.
A version bump on `dev` is optional: App² offers any change to managed files and reports
**✓ Up to date** only when the files and version match what is installed. A lower `version` is
still offered, marked **⚠ Older version** with an **Install older version** button.
Versions compare as dotted numbers with an optional pre-release suffix:
`1.2.46 < 1.2.47-dev.3 < 1.2.47`, so a dev build can read as newer than its release.

App² first asks GitHub for the branch's newest commit. When that is the installed
commit (or one a full check already found identical), it reports **App is up to
date** without downloading. By default App² checks only on request; users can opt into **Check for updates automatically** (rate-limited to once every 12 hours per app and for App²) in Settings or inside any update dialog. Otherwise it
reads only the new `manifest.json` and asks GitHub to compare the installed commit
with the new one (one request returning both the commits and the changed files).
The review is built from that, before any package file is downloaded: **What's new**
shows the new manifest's `whatsNew` notes for each version newer than the installed one
and no newer than the offered one (newest first, at most five versions, then "+ N
earlier versions"). When the offered version has no notes (no field, a `dev` branch
with the same version, or an older version), it lists the newest commit subjects
instead (with "+ N more commits"). **Show changed files**
lists the added (+), changed (~) and removed (−) files. If no managed file changed and
the version is the same, it reports **✓ Up to date**. Only after **Update** does
App² download the reviewed commit, four files at a time with a progress bar, while
the app keeps running. Managed files the publisher did not touch are copied from the
workspace when they still match the hashes recorded at the last install, so only the
changed files are fetched. That download runs as part of the update operation, so it
survives rotation. Reviewing several apps' updates in a row from the library uses the same
commit-first review for each app. The library refresh (`↻`) and **Settings → Check
updates** also compare commits when the version is unchanged, flagging managed-file
updates and remembering commits already found unchanged.

When GitHub's comparison cannot describe the update exactly, App² downloads the whole
package and compares it file by file before the review, as before: an app being linked
for the first time, a source in another repository (a fork), a commit that is older
than or has diverged from the installed one, a failed comparison, or one listing
GitHub's maximum of 300 files. The review then says why commits are not listed, for
example that the commit is N commits behind the installed version. Downloads left
behind by an interrupted check or update are removed when App² next starts.

## Publishing a subapp update

1. Work in the publisher repo. Update version/ownership metadata and keep user
   records compatible. Publish only when the user explicitly authorizes commit
   and push. GitHub cannot serve local uncommitted changes.
2. For a local preview, run:
   `python3 scripts/package_subapp.py /absolute/subapp/path /tmp/App.zip`.
   For Lingomage use `--preview` to name the separate installation LingoMage Preview.
   The script uses declared empty seed defaults, excludes unlisted files, and
   emits a deterministic ZIP plus `.checks.json` with source revision and hashes.
   `buildDirty` distinguishes a local preview from a published revision.
   To try it on a phone, push the ZIP to Downloads and import it through the library's ZIP
   picker as a separate app; never import over the user's app. To check what landed, export
   that app through the UI and compare its ZIP hashes with `.checks.json`.
3. For a published update, tap Update (it checks GitHub at once), review source,
   commit and file changes, then confirm. If managed code changes after review, check again. Reload occurs
   after installation.
   No APK rebuild is needed for subapp-only changes.
4. Report revision, verification result and any blockers. Inspect verbose logs
   only on failure; avoid repeated repository scans or full UI dumps.

## Web API

```js
import { updates } from './bridge.js';
if (updates.available) {
  const status = await updates.status(); // null on level <= 11 hosts or unsupported builders
  await updates.open();
}
```

The `open()` Promise resolves `true` when native review opens, not when installation
completes; native review also accepts `action: 'status'` returning `{supported: true, version, availableVersion, hostAvailableVersion, autoCheck, linked, source}` and dispatches `app2:updates` when closed. It rejects on an unavailable channel or timeout. Only the owning HTTPS
origin and main frame can inspect or open review. Callers cannot supply download endpoints
or silently install. Browsers, development mocks, and Chimera standalone hosts report unavailable.


## Updating a subapp and App² together

A subapp's new version often relies on the App² released with it, so App² steers
people to update App² first. Two cases are distinguished:

- **Hard requirement.** The new package's `minimumHostVersionCode` is higher than
  `HostCompatibility.LEVEL`. The install is refused (see [publisher
  contract](#publisher-contract)), and the in-app banner's update sheet shows the subapp
  as locked behind the App² update. This is the only reliable guard: publishers raise the
  level in the same commit that starts depending on new host behavior.
- **Soft case.** An App² update is pending but the package does not require it. The
  subapp can still be updated alone, but every subapp review (banner, library, Settings,
  `updates.open()`) shows a warning to update App² first. The warning never blocks the
  update and does not make the library's update list ask for a review.

The library has one list for everything (`UpdatesSheet`): App² and every app with an
update, ticked, behind one **Update** button, laid out like a standalone app's update sheet.
It opens from the App² banner, from **Settings → About** and from the "updates found" message
when App² is also new. With App² ticked, App² installs first: the ticked apps are recorded
in `ChainedUpdate`, and when the library next opens on the newer App² it updates each of them,
except those with warnings. A subapp that needs the new App² is ticked together with it. An
app stays recorded until it was updated, failed or needs a review; **Not now**, **Cancel** and
an App²-less **Update** clear the record.

When the runtime banner finds both updates, Review opens one sheet whose main action is
**Update both** (`UpdateBothSheet`). It records the subapp in `ChainedUpdate`, downloads
App² and hands it to Android's installer, which ends the process. The newer App² takes the
record the first time the library or that subapp's runtime starts (the runtime only for its
own app), checks the subapp update again on the new host, and installs it at once unless the review has warnings
(edited files, a source change, an older version), in which case the review opens. The
record is ignored while App² has not been replaced and expires after six hours, so a
cancelled installer does not start an update later.

## Runtime coordination

Update installation runs as an owned background workspace operation. Only sessions of the affected app are suspended; App² does not pause process-wide WebView timers. The affected document reloads after the transaction. Updates never change the app's permissions (AI, notifications, Internet): decisions are kept after ordinary updates, an accepted publisher identity change, failed updates and recovery, and nothing is granted automatically. Native permission storage is outside the workspace and is not part of the update transaction or recovery backup.

The shared text-history restore now stages a complete replacement and preserves binary/unknown files. It remains a bounded text history, not an all-file backup. See [architecture](ARCHITECTURE.md).
