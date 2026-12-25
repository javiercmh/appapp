package com.wynh.appapp.updates

import android.content.Context
import androidx.core.content.edit
import com.wynh.appapp.BuildConfig

/**
 * The subapp updates that follow an App² update. Installing App² restarts it, so the apps chosen
 * together with it are remembered here until each has had its turn.
 */
class ChainedUpdate internal constructor(
    private val prefs: android.content.SharedPreferences,
    private val installedBuild: Long = BuildConfig.VERSION_CODE.toLong(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Replaces whatever an earlier tap left: only what was chosen last may follow. */
    fun save(appIds: Collection<String>) {
        if (appIds.isEmpty()) return clear()
        prefs.edit {
            remove(KEY_ONE)
            putString(KEY_APPS, appIds.joinToString("\n")); putLong(KEY_FROM, installedBuild); putLong(KEY_AT, now())
        }
    }

    /**
     * The apps whose updates are due, once App² is newer than when [save] ran; empty before that.
     * [only] limits the answer to one app. They stay listed until [done].
     */
    fun due(only: String? = null): Set<String> {
        val apps = saved()
        if (apps.isEmpty()) return apps
        if (now() - prefs.getLong(KEY_AT, 0L) !in 0..MAX_AGE_MS) { clear(); return emptySet() }
        if (installedBuild <= prefs.getLong(KEY_FROM, Long.MAX_VALUE)) return emptySet()
        return if (only == null) apps else apps.filterTo(mutableSetOf()) { it == only }
    }

    /** The app was updated, failed, or now waits for the user's own review. */
    fun done(appId: String) {
        val apps = saved()
        if (appId !in apps) return
        val left = apps - appId
        if (left.isEmpty()) clear()
        else prefs.edit { remove(KEY_ONE); putString(KEY_APPS, left.joinToString("\n")) }
    }

    fun clear() = prefs.edit { remove(KEY_ONE); remove(KEY_APPS); remove(KEY_FROM); remove(KEY_AT) }

    private fun saved(): Set<String> = (prefs.getString(KEY_APPS, null) ?: prefs.getString(KEY_ONE, null))
        ?.split("\n")?.filterTo(mutableSetOf()) { it.isNotEmpty() }.orEmpty()

    companion object {
        internal const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
        /** Written by App² 1.22.0 and earlier, which chained a single app. */
        private const val KEY_ONE = "app"
        private const val KEY_APPS = "apps"
        private const val KEY_FROM = "from_build"
        private const val KEY_AT = "saved_at"
        fun of(context: Context) = ChainedUpdate(context.getSharedPreferences("chained_update", Context.MODE_PRIVATE))
    }
}
