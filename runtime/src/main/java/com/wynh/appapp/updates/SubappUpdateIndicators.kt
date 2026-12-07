package com.wynh.appapp.updates

import androidx.core.content.edit
import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.wynh.appapp.workspace.SubappRecord

/**
 * What a check read about an update from [base] (the installed commit) to [commit]; enough to show its
 * review. [tree] holds the package files' Git blob IDs, read when [comparison] cannot describe the update.
 */
data class UpdateDetails(val source: GitHubSource, val base: String, val commit: String, val pkg: UpdatePackage, val comparison: Comparison?, val tree: Map<String, String>? = null)

/** Native metadata, outside subapp workspaces and exports. Failed checks do not overwrite it. */
class SubappUpdateIndicators internal constructor(private val prefs: SharedPreferences) {
    private val gson = Gson()
    fun record(id: String, version: VersionUpdateChecker.PublishedVersion, details: UpdateDetails? = null) {
        prefs.edit {
            putString(id, gson.toJson(version))
            if (details != null) putString(detailsKey(id), gson.toJson(details))
        }
    }
    fun clear(id: String) { prefs.edit { remove(id); remove(detailsKey(id)) } }
    /** What the check read about exactly [version] for an app installed at [base], or null: the caller then asks GitHub. */
    fun details(id: String, version: VersionUpdateChecker.PublishedVersion, base: String?): UpdateDetails? =
        runCatching { gson.fromJson(prefs.getString(detailsKey(id), null), UpdateDetails::class.java) }.getOrNull()
            ?.takeIf { it.source == version.source && it.commit == version.commit && it.base == base }
    private fun detailsKey(id: String) = "$id|details"
    internal fun matching(id: String, source: GitHubSource?, installedVersion: String?, installedCommit: String? = null): VersionUpdateChecker.PublishedVersion? {
        val value = runCatching { gson.fromJson(prefs.getString(id, null), VersionUpdateChecker.PublishedVersion::class.java) }.getOrNull()
            ?: return null
        if (source != value.source || !runCatching { VersionUpdateChecker.isApplicable(value, installedVersion, installedCommit) }.getOrDefault(false)) {
            clear(id); return null
        }
        return value.takeIf { it.commit.matches(Regex("[a-f0-9]{40}")) }
    }
    fun available(record: SubappRecord): VersionUpdateChecker.PublishedVersion? {
        if (!record.workspaceDir.isDirectory) { clear(record.id); return null }
        return runCatching {
            val updater = WorkspaceUpdater(record.directory)
            val installed = updater.installed()
            matching(record.id, installed?.source, updater.currentVersion(), installed?.commit)
        }.getOrNull()
    }
    companion object {
        fun of(context: Context) = SubappUpdateIndicators(context.getSharedPreferences("subapp_version_updates", Context.MODE_PRIVATE))
    }
}
