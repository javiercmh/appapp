package com.wynh.chimera

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import com.google.gson.JsonParser
import com.wynh.appapp.host.HostCompatibility
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.updates.GitHubClient
import com.wynh.appapp.updates.GitHubSource
import com.wynh.appapp.updates.GitHubUpdateDownloader
import com.wynh.appapp.updates.HostUpdateDownloader
import com.wynh.appapp.updates.InstalledUpdate
import com.wynh.appapp.updates.UpdatePackage
import com.wynh.appapp.updates.UpdatePreview
import com.wynh.appapp.updates.UpdateReviewCopy
import com.wynh.appapp.updates.VersionUpdateChecker
import com.wynh.appapp.updates.WorkspaceLocks
import com.wynh.appapp.updates.WorkspaceUpdater
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.WorkspaceOperations
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * Update logic of a standalone Chimera app. Two things can be new, and the user sees them as one list:
 * the app's own content (files from the GitHub branch of the channel, applied in place) and the app
 * itself (an APK from the release feed of the same repository, installed by Android).
 */
class ChimeraUpdates(
    private val context: Context,
    private val record: SubappRecord,
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    data class ContentUpdate(val source: GitHubSource, val commit: String, val pkg: UpdatePackage) {
        val version: String get() = pkg.version
    }
    data class Found(val content: ContentUpdate?, val app: VersionUpdateChecker.Release?, val failed: Boolean) {
        val any: Boolean get() = content != null || app != null
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val appDir = File(context.filesDir, "subapps/${record.id}")
    val appId: String get() = record.id

    /** A Dev install (`.dev` application ID) follows Dev releases for both the app and its content. */
    val devInstall: Boolean get() = context.packageName.endsWith(".dev")

    /**
     * The install's track, fixed by which app it is: the production app follows Stable (`main` and
     * `v<version>` releases), the `.dev` app follows Dev (`dev` and `chimera-dev-<N>` pre-releases).
     * The two are separate apps with separate libraries, so there is no setting to mix them.
     */
    val channel: String get() = if (devInstall) DEV else STABLE

    var autoCheck: Boolean
        get() = prefs.getBoolean(KEY_AUTO, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO, value).apply() }

    val lastChecked: Long get() = prefs.getLong(KEY_LAST, 0L)
    val branch: String get() = if (channel == DEV) "dev" else "main"

    /** The version the installed content is at. */
    fun installedVersion(): String? = WorkspaceUpdater(appDir).currentVersion()

    /** Where the other track's app can be downloaded: the newest Dev pre-releases, or the latest stable release. */
    fun otherAppUrl(): String? {
        val source = linkedInstall(WorkspaceUpdater(appDir))?.source ?: return null
        val releases = "https://github.com/${source.owner}/${source.repository}/releases"
        return if (devInstall) "$releases/latest" else "$releases?q=chimera-dev&expanded=true"
    }

    /** Updates found by the last check, readable without the network. */
    fun cached(): Pair<String?, String?> = cached(prefs, installedBuild())

    /** Also due on the first launch of a new APK: content that needed it can now be offered. */
    fun due(now: Long = System.currentTimeMillis()): Boolean =
        autoCheck && (now - lastChecked >= CHECK_INTERVAL_MS || prefs.getLong(KEY_CHECKED_BUILD, 0L) != installedBuild())

    private fun installedBuild(): Long =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    /** Whether the user already dismissed the banner for exactly these updates. */
    fun dismissed(found: Found): Boolean = prefs.getString(KEY_DISMISSED, null) == signature(found)
    fun dismiss(found: Found) { prefs.edit().putString(KEY_DISMISSED, signature(found)).apply() }
    private fun signature(found: Found) = "${found.content?.commit}|${found.app?.tag}"

    fun status(): SubappUpdateStatus {
        val installed = WorkspaceUpdater(appDir).let { linkedInstall(it) to it.currentVersion() }
        val (content, app) = cached()
        return SubappUpdateStatus(
            version = installed.second, availableVersion = content, hostAvailableVersion = app,
            autoCheck = autoCheck, linked = installed.first != null, source = installed.first?.source?.display,
        )
    }

    /** Blocking; call from a background thread. */
    fun check(): Found {
        val updater = WorkspaceUpdater(appDir)
        val installed = linkedInstall(updater) ?: return Found(null, null, false)
        val app = runCatching { appRelease(installed.source) }
        val content = runCatching { contentUpdate(updater, installed.source, installed.commit) }
        record(prefs, System.currentTimeMillis(), installedBuild(), content.map { it?.version }, app.map { it?.version })
        return Found(content.getOrNull(), app.getOrNull(), content.isFailure || app.isFailure)
    }

    fun checkContent(): ContentUpdate? {
        val updater = WorkspaceUpdater(appDir)
        val installed = linkedInstall(updater) ?: return null
        return contentUpdate(updater, installed.source, installed.commit).also {
            found(prefs, installedBuild()).putString(KEY_FOUND_CONTENT, it?.version).apply()
        }
    }

    fun checkApp(): VersionUpdateChecker.Release? {
        val installed = linkedInstall(WorkspaceUpdater(appDir)) ?: return null
        return appRelease(installed.source).also { found(prefs, installedBuild()).putString(KEY_FOUND_APP, it?.version).apply() }
    }

    private fun contentUpdate(updater: WorkspaceUpdater, followed: GitHubSource, installedCommit: String): ContentUpdate? {
        val source = followed.copy(branch = branch)
        val checker = VersionUpdateChecker(connect)
        val package_ = checker.subappPackage(source)
        val pkg = package_.pkg ?: return null
        // Content that needs a newer app engine is offered through the app update instead.
        if (pkg.minimumHostVersion > HostCompatibility.LEVEL) return null
        val published = package_.published
        val comparison = UpdateReviewCopy.compareVersions(published.version, updater.currentVersion() ?: return null) ?: return null
        val newer = comparison > 0 ||
            // An installed commit GitHub does not know (a content digest) cannot be compared; versions then decide alone.
            (comparison == 0 && published.commit != installedCommit &&
                runCatching { checker.compare(source, installedCommit, published.commit).status == "ahead" }.getOrDefault(false))
        return if (newer) ContentUpdate(source, published.commit, pkg) else null
    }

    /** The newest APK of this install's own track in the repository's releases. */
    private fun appRelease(source: GitHubSource): VersionUpdateChecker.Release? {
        val client = GitHubClient(connect, USER_AGENT, 2L * 1024 * 1024, timeoutMillis = 30_000)
        val text = client.get("https://api.github.com/repos/${source.owner}/${source.repository}/releases?per_page=100", 2L * 1024 * 1024, "application/vnd.github+json").toString(Charsets.UTF_8)
        val installedCode = PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))
        val installedName = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        return parseApp(text, source, devInstall, installedCode, installedName)
    }

    /** The new content names another publisher ID or repository than the installed one. */
    data class PublisherChange(val previousAppId: String, val appId: String, val previousSource: GitHubSource, val source: GitHubSource)

    /** What the user is shown before anything of [update] but its manifest is downloaded. */
    data class ContentReview(
        val update: ContentUpdate,
        val installedCommit: String,
        val installedVersion: String,
        /** Which files the update adds, changes and removes; null when GitHub could not list the new files. */
        val preview: UpdatePreview?,
        /** Managed files the user changed since the last install; the update replaces them. */
        val edited: List<String>,
        /** Allowed, but the user must be warned before installing. */
        val publisherChange: PublisherChange?,
        /** Files the workspace already holds with the new content, with their hashes; they are not downloaded. */
        internal val reusable: Map<String, String>,
    )

    /** How the publisher of [pkg] differs from the installed one, if it does. */
    private fun publisherChange(installed: InstalledUpdate, pkg: UpdatePackage): PublisherChange? =
        publisherChange(installed.appId, installed.source.copy(branch = branch), pkg.appId, pkg.source.copy(branch = branch))

    /**
     * Describes [update] from its manifest and one listing of the new commit's files. The package is
     * downloaded only by [applyContent], after the user chose to update; without the listing the
     * review just cannot name the changed files. Blocking.
     */
    fun reviewContent(update: ContentUpdate): ContentReview {
        val updater = WorkspaceUpdater(appDir)
        val installed = requireNotNull(updater.installed()) { "No installed content" }
        require(update.source == installed.source.copy(branch = branch)) { "The update source differs from the installed repository" }
        val tree = runCatching { GitHubUpdateDownloader(stagingDir, connect).tree(update.source, update.commit, update.pkg) }.getOrNull()
        return synchronized(WorkspaceLocks.forWorkspace(record.workspaceDir)) {
            val plan = tree?.let { updater.plan(update.pkg, it, update.source) }
            ContentReview(
                update, installed.commit, installed.version, plan?.preview, updater.edited(),
                publisherChange(installed, update.pkg), plan?.reusable.orEmpty(),
            )
        }
    }

    private val stagingDir get() = File(context.cacheDir, "chimera-update")

    /**
     * Downloads the reviewed content and applies it in place with a recovery snapshot. Blocking. The
     * caller must have warned the user about [ContentReview.publisherChange], if there is one; the new
     * repository is then the one later checks follow. The download is deleted before this returns.
     */
    fun applyContent(
        review: ContentReview,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
        installing: () -> Unit = {},
        installed: () -> Unit = {}
    ) = synchronized(stagingLock) {
        val update = review.update
        val updater = WorkspaceUpdater(appDir)
        val before = requireNotNull(updater.installed()) { "No installed content" }
        require(update.source == before.source.copy(branch = branch)) { "The update source differs from the installed repository" }
        // The lock is held until the install ends, so whatever is staged now was left by a crashed process.
        GitHubUpdateDownloader.sweepStaged(stagingDir)
        val download = GitHubUpdateDownloader(stagingDir, connect).download(
            update.source, HostCompatibility.LEVEL.toLong(), knownCommit = update.commit,
            reuse = { path, target -> review.reusable[path]?.let { updater.copyIfUnchanged(path, it, target) } ?: false },
            progress = progress,
        )
        try {
            // For the next APK's bundle installer; without it that bundle wins at the same version.
            val commitTime = runCatching { commitTime(update.source, download.commit) }.getOrNull()
            WorkspaceOperations.run(record.workspaceDir, replacement = true) {
                val current = requireNotNull(updater.installed())
                require(current.commit == review.installedCommit) { "The installed app changed. Review the update again." }
                require(download.pkg == update.pkg) { "The downloaded content is not the offered version." }
                val change = publisherChange(current, download.pkg)
                require(change == review.publisherChange) { "The publisher changed. Review the update again." }
                require((UpdateReviewCopy.compareVersions(download.pkg.version, current.version) ?: -1) >= 0) { "The update is older than the installed app." }
                installing()
                updater.install(download.pkg, download.directory, download.commit, HostCompatibility.LEVEL.toLong(), acceptMismatch = true, source = change?.source ?: update.source)
                commitTime?.let { runCatching { ContentUpdateRecord.write(appDir, download.commit, it) } }
                installed()
            }
        } finally {
            download.directory.deleteRecursively()
        }
        prefs.edit().remove(KEY_FOUND_CONTENT).apply()
    }

    private fun commitTime(source: GitHubSource, commit: String): Long {
        val client = GitHubClient(connect, USER_AGENT, 64L * 1024, timeoutMillis = 30_000)
        val text = client.get("https://api.github.com/repos/${source.owner}/${source.repository}/git/commits/$commit", 64L * 1024, "application/vnd.github+json").toString(Charsets.UTF_8)
        return Instant.parse(JsonParser.parseString(text).asJsonObject.getAsJsonObject("committer").get("date").asString).epochSecond
    }

    /** Downloads and verifies the APK of [release]; the file is only ever an update of this very app. Blocking. */
    fun downloadApp(release: VersionUpdateChecker.Release, progress: (Long) -> Unit): File {
        val downloader = HostUpdateDownloader(File(context.cacheDir, "host-update"), connect)
        val file = downloader.existing(release) ?: downloader.download(release, progress)
        if (!isUpdate(file)) { file.delete(); error("Not an update for this app") }
        return file
    }

    @Suppress("DEPRECATION")
    private fun isUpdate(apk: File): Boolean {
        val packages = context.packageManager
        val info = packages.getPackageArchiveInfo(apk.path, 0) ?: return false
        return info.packageName == context.packageName &&
            PackageInfoCompat.getLongVersionCode(info) > PackageInfoCompat.getLongVersionCode(packages.getPackageInfo(context.packageName, 0))
    }

    /** The installed content, or null when this build carries no update source (see [isUnlinkedSource]). */
    private fun linkedInstall(updater: WorkspaceUpdater) = updater.installed()?.takeUnless { isUnlinkedSource(it.source) }

    companion object {
        const val STABLE = "stable"
        const val DEV = "dev"
        private const val PREFS = "chimera_updates"
        private const val KEY_AUTO = "auto"
        private const val KEY_LAST = "last_checked"
        private const val KEY_CHECKED_BUILD = "checked_build"
        private const val KEY_FOUND_CONTENT = "found_content"
        private const val KEY_FOUND_APP = "found_app"
        private const val KEY_FOUND_BUILD = "found_build"
        private const val KEY_DISMISSED = "dismissed"
        private const val CHECK_INTERVAL_MS = 12L * 60 * 60 * 1000
        private const val USER_AGENT = "Chimera-Updater"

        /**
         * Keeps what a check learnt. A half that failed keeps what was found before, and the check stays
         * due, so a failure at launch does not hide updates for the next interval.
         */
        internal fun record(prefs: android.content.SharedPreferences, now: Long, build: Long, content: Result<String?>, app: Result<String?>) {
            val edit = found(prefs, build)
            content.onSuccess { edit.putString(KEY_FOUND_CONTENT, it) }
            app.onSuccess { edit.putString(KEY_FOUND_APP, it) }
            if (content.isSuccess && app.isSuccess) edit.putLong(KEY_LAST, now).putLong(KEY_CHECKED_BUILD, build)
            edit.apply()
        }

        /** What an earlier APK found may be installed by now, so only this build's findings count. */
        internal fun cached(prefs: android.content.SharedPreferences, build: Long): Pair<String?, String?> =
            if (prefs.getLong(KEY_FOUND_BUILD, 0L) != build) null to null
            else prefs.getString(KEY_FOUND_CONTENT, null) to prefs.getString(KEY_FOUND_APP, null)

        /** An editor for new findings of [build]; those of another APK are dropped first. */
        private fun found(prefs: android.content.SharedPreferences, build: Long): android.content.SharedPreferences.Editor {
            val edit = prefs.edit()
            if (prefs.getLong(KEY_FOUND_BUILD, 0L) != build) edit.remove(KEY_FOUND_CONTENT).remove(KEY_FOUND_APP)
            return edit.putLong(KEY_FOUND_BUILD, build)
        }

        /** Held while a content update downloads and installs, so only one uses the staging cache. */
        private val stagingLock = Any()

        /**
         * Bundles whose subapp declares no `app2Update` get this placeholder source from the chimera CLI
         * (`stage_payload`); it points at no repository, so such an app is not linked to any update source.
         */
        internal fun isUnlinkedSource(source: GitHubSource) =
            source.owner.equals("chimera", ignoreCase = true) && source.repository.equals("bundled", ignoreCase = true)

        /** Null when the publisher ID and repository (any branch) are the ones installed. */
        internal fun publisherChange(oldAppId: String, oldSource: GitHubSource, appId: String, source: GitHubSource): PublisherChange? {
            val sameRepository = oldSource.owner.equals(source.owner, ignoreCase = true) && oldSource.repository.equals(source.repository, ignoreCase = true)
            return if (oldAppId == appId && sameRepository) null else PublisherChange(oldAppId, appId, oldSource, if (sameRepository) oldSource else source)
        }

        /** Picks the newest release of the install's track that is newer than the installed build. */
        internal fun parseApp(text: String, source: GitHubSource, dev: Boolean, installedCode: Long, installedName: String): VersionUpdateChecker.Release? {
            var best: VersionUpdateChecker.Release? = null
            for (item in JsonParser.parseString(text).asJsonArray) {
                val obj = item.asJsonObject
                if (obj.get("draft").asBoolean || obj.get("prerelease").asBoolean != dev) continue
                val tag = obj.get("tag_name").asString
                val build: Long?
                val version: String
                if (dev) {
                    build = Regex("chimera-dev-([0-9]+)").matchEntire(tag)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                    version = "build $build"
                    if (build <= installedCode) continue
                    if (best != null && build <= best.devBuild!!) continue
                } else {
                    if (!Regex("v?[0-9]+(?:\\.[0-9]+)*").matches(tag)) continue
                    build = null
                    version = tag.removePrefix("v")
                    if ((UpdateReviewCopy.compareVersions(version, installedName) ?: continue) <= 0) continue
                    if (best != null && (UpdateReviewCopy.compareVersions(version, best.version) ?: continue) <= 0) continue
                }
                val apk = apk(obj, source, tag) ?: continue
                best = VersionUpdateChecker.Release(
                    version = version, url = "https://github.com/${source.owner}/${source.repository}/releases/tag/$tag",
                    devBuild = build, tag = tag, notes = obj.get("body")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(), apk = apk,
                )
            }
            return best
        }

        private fun apk(release: com.google.gson.JsonObject, source: GitHubSource, tag: String): VersionUpdateChecker.Apk? = runCatching {
            val apks = release.getAsJsonArray("assets").map { it.asJsonObject }.filter { it.get("name").asString.endsWith(".apk") }
            val named = apks.filter { it.get("name").asString.endsWith("-github.apk") }
            val asset = if (named.isNotEmpty()) named.single() else apks.single {
                !it.get("name").asString.endsWith("-store.apk")
            }
            val name = asset.get("name").asString
            require(name.matches(Regex("[A-Za-z0-9._-]+")))
            val sha256 = requireNotNull(Regex("sha256:([0-9a-f]{64})").matchEntire(asset.get("digest").asString)).groupValues[1]
            val size = asset.get("size").asLong
            require(size in 1..HostUpdateDownloader.MAX_BYTES)
            VersionUpdateChecker.Apk("https://github.com/${source.owner}/${source.repository}/releases/download/$tag/$name", size, sha256)
        }.getOrNull()
    }
}
