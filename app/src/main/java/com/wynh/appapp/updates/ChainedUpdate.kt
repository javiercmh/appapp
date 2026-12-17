package com.wynh.appapp.updates

import android.content.Context
import androidx.core.content.edit
import com.wynh.appapp.BuildConfig

/**
 * "Update both": installing App² ends this process, so the subapp update that follows is
 * remembered here and taken up by whichever screen the newer App² opens first. It expires, so a
 * cancelled installer does not leave an update to start days later.
 */
class ChainedUpdate internal constructor(
    private val prefs: android.content.SharedPreferences,
    private val installedBuild: Long = BuildConfig.VERSION_CODE.toLong(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun save(appId: String) = prefs.edit {
        putString(KEY_APP, appId); putLong(KEY_FROM, installedBuild); putLong(KEY_AT, now())
    }

    /**
     * The app whose update follows, once App² is newer than when [save] ran; null before that, or
     * when [only] names another app. Taking it clears it.
     */
    fun take(only: String? = null): String? {
        val app = prefs.getString(KEY_APP, null) ?: return null
        if (now() - prefs.getLong(KEY_AT, 0L) !in 0..MAX_AGE_MS) { clear(); return null }
        if (installedBuild <= prefs.getLong(KEY_FROM, Long.MAX_VALUE) || (only != null && only != app)) return null
        clear()
        return app
    }

    fun clear() = prefs.edit { remove(KEY_APP); remove(KEY_FROM); remove(KEY_AT) }

    companion object {
        internal const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
        private const val KEY_APP = "app"
        private const val KEY_FROM = "from_build"
        private const val KEY_AT = "saved_at"
        fun of(context: Context) = ChainedUpdate(context.getSharedPreferences("chained_update", Context.MODE_PRIVATE))
    }
}
