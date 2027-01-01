package com.wynh.appapp.settings

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import androidx.webkit.WebViewCompat
import com.google.gson.Gson
import com.wynh.appapp.updates.VersionUpdateChecker

/**
 * Manages persistent user preferences and settings for AppApp (App²).
 */
class AppSettingsManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    companion object {
        private const val PREFS_NAME = "appapp_settings"
        const val KEY_MAX_HISTORY_SNAPSHOTS = "max_history_snapshots"
        const val KEY_LAST_BACKUP_AT = "last_backup_at_millis"
        const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        const val KEY_PULL_TO_CHECK_UPDATES = "pull_to_check_updates"
        const val KEY_LAST_HOST_AUTO_CHECK = "last_host_auto_check_at_millis"
        const val KEY_DISMISSED_HOST_TAG = "dismissed_host_update_tag"
        const val KEY_CACHED_HOST_RELEASE = "cached_host_update_release"
        const val KEY_SUBAPP_CHECK_PREFIX = "last_subapp_auto_check_"
        const val KEY_SUBAPP_DISMISSED_PREFIX = "dismissed_subapp_commit_"

        const val DEFAULT_MAX_HISTORY_SNAPSHOTS = 4
        const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
        private const val TRUSTED_APK_PREFIX = "https://github.com/javiercmh/appapp/releases/download/"
    }

    var maxHistorySnapshots: Int
        get() = prefs.getInt(KEY_MAX_HISTORY_SNAPSHOTS, DEFAULT_MAX_HISTORY_SNAPSHOTS)
        set(value) {
            prefs.edit { putInt(KEY_MAX_HISTORY_SNAPSHOTS, value) }
        }

    var lastBackupAtMillis: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_AT, 0L)
        set(value) {
            prefs.edit { putLong(KEY_LAST_BACKUP_AT, value) }
        }

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, false)
        set(value) {
            prefs.edit { putBoolean(KEY_AUTO_CHECK_UPDATES, value) }
        }

    var pullToCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_PULL_TO_CHECK_UPDATES, true)
        set(value) {
            prefs.edit { putBoolean(KEY_PULL_TO_CHECK_UPDATES, value) }
        }

    var lastHostAutoCheckAtMillis: Long
        get() = prefs.getLong(KEY_LAST_HOST_AUTO_CHECK, 0L)
        set(value) {
            prefs.edit { putLong(KEY_LAST_HOST_AUTO_CHECK, value) }
        }

    var dismissedHostUpdateTag: String?
        get() = prefs.getString(KEY_DISMISSED_HOST_TAG, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit { if (value.isNullOrBlank()) remove(KEY_DISMISSED_HOST_TAG) else putString(KEY_DISMISSED_HOST_TAG, value) }
        }

    fun lastSubappAutoCheckAtMillis(appId: String): Long =
        prefs.getLong("$KEY_SUBAPP_CHECK_PREFIX$appId", 0L)

    fun setLastSubappAutoCheckAtMillis(appId: String, timestampMillis: Long) {
        prefs.edit { putLong("$KEY_SUBAPP_CHECK_PREFIX$appId", timestampMillis) }
    }

    fun dismissedSubappUpdateCommit(appId: String): String? =
        prefs.getString("$KEY_SUBAPP_DISMISSED_PREFIX$appId", null)?.takeIf { it.isNotBlank() }

    fun setDismissedSubappUpdateCommit(appId: String, commit: String?) {
        val key = "$KEY_SUBAPP_DISMISSED_PREFIX$appId"
        prefs.edit { if (commit.isNullOrBlank()) remove(key) else putString(key, commit) }
    }

    fun clearSubappAutoCheckState(appId: String) {
        prefs.edit {
            remove("$KEY_SUBAPP_CHECK_PREFIX$appId")
            remove("$KEY_SUBAPP_DISMISSED_PREFIX$appId")
        }
    }

    fun cachedHostUpdate(): VersionUpdateChecker.Release? {
        val raw = prefs.getString(KEY_CACHED_HOST_RELEASE, null) ?: return null
        val release = runCatching { gson.fromJson(raw, VersionUpdateChecker.Release::class.java) }.getOrNull() ?: return null
        if (release.version.isBlank() || release.tag.isBlank() || !release.url.startsWith("https://github.com/javiercmh/appapp/releases/")) {
            return null
        }
        val apk = release.apk?.takeIf { it.url.startsWith(TRUSTED_APK_PREFIX) && it.size > 0 && it.sha256.length == 64 }
        return if (apk === release.apk) release else release.copy(apk = apk)
    }

    fun setCachedHostUpdate(release: VersionUpdateChecker.Release?) {
        prefs.edit {
            if (release == null) remove(KEY_CACHED_HOST_RELEASE)
            else putString(KEY_CACHED_HOST_RELEASE, gson.toJson(release))
        }
    }

    /**
     * Returns clean App² application version string (e.g. "1.0 (Build 1)").
     */
    fun getAppVersion(): String {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode.toLong()
            }
            "${pInfo.versionName} (Build $versionCode)"
        } catch (_: Exception) {
            "1.0"
        }
    }

    /**
     * Returns the installed Chromium WebView engine version number (e.g. "131.0.6778.135").
     */
    fun getWebViewEngineVersion(): String {
        return try {
            val pkg = WebViewCompat.getCurrentWebViewPackage(context)
            pkg?.versionName ?: "System Default"
        } catch (_: Exception) {
            "System Default"
        }
    }
}
