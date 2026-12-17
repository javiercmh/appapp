package com.wynh.appapp.ai

import android.content.Context
import android.content.SharedPreferences
import com.wynh.appapp.ai.auth.EncryptedApiKeyStore
import com.wynh.appapp.ai.auth.EncryptedCredentialStore
import java.io.File

/**
 * The AI services App² kept for all apps before each subapp got its own (1.17.0): one shared
 * preferences file and five encrypted stores. [moveTo] hands them to one subapp, once.
 */
object LegacyAiServices {
    private val legacy = SubappAiStorageSpec.forApp("legacy", legacySingleApp = true)

    /** Whether shared services from before 1.17.0 are still stored. Cheap: checks files only. */
    fun present(context: Context): Boolean {
        val app = context.applicationContext
        return storeFiles(legacy).any { File(app.noBackupFilesDir, it).exists() } ||
            File(app.applicationInfo.dataDir, "shared_prefs/${legacy.prefsName}.xml").exists()
    }

    /**
     * Re-encrypts the shared services into [appId]'s own storage, then deletes the shared copy.
     * Does nothing and returns false when [appId] already has services of its own, so nothing it
     * set up is overwritten. Call before [AppAiManager.forApp] first opens [appId].
     */
    fun moveTo(context: Context, appId: String): Boolean {
        val app = context.applicationContext
        val target = SubappAiStorageSpec.forApp(appId)
        val targetPrefs = app.getSharedPreferences(target.prefsName, Context.MODE_PRIVATE)
        if (targetPrefs.all.isNotEmpty() || storeFiles(target).any { File(app.noBackupFilesDir, it).exists() }) return false

        val legacyPrefs = app.getSharedPreferences(legacy.prefsName, Context.MODE_PRIVATE)
        try {
            // A store that no longer unlocks was unusable before the move too; it is dropped with the rest.
            if (File(app.noBackupFilesDir, legacy.chatGptFile).exists()) {
                runCatching { EncryptedCredentialStore(app, legacy.chatGptAlias, legacy.chatGptFile, legacy.chatGptAad).read() }.getOrNull()
                    ?.let(EncryptedCredentialStore(app, target.chatGptAlias, target.chatGptFile, target.chatGptAad)::write)
            }
            keyStores(app, legacy).zip(keyStores(app, target)).forEach { (from, to) ->
                runCatching { from.read() }.getOrNull()?.let(to::write)
            }
            copy(legacyPrefs, targetPrefs)
        } catch (e: Exception) {
            // Leave the shared copy as it was and the target empty, so a later start can try again.
            EncryptedCredentialStore(app, target.chatGptAlias, target.chatGptFile, target.chatGptAad).reset()
            keyStores(app, target).forEach { it.reset() }
            targetPrefs.edit().clear().commit()
            throw e
        }

        EncryptedCredentialStore(app, legacy.chatGptAlias, legacy.chatGptFile, legacy.chatGptAad).reset()
        keyStores(app, legacy).forEach { it.reset() }
        legacyPrefs.edit().clear().commit()
        app.deleteSharedPreferences(legacy.prefsName)
        return true
    }

    private fun storeFiles(spec: SubappAiStorageSpec) =
        listOf(spec.chatGptFile, spec.openRouterFile, spec.geminiFile, spec.claudeFile, spec.customFile)

    private fun keyStores(app: Context, spec: SubappAiStorageSpec) = listOf(
        EncryptedApiKeyStore(app, spec.openRouterAlias, spec.openRouterFile, "OpenRouter key", spec.openRouterAad),
        EncryptedApiKeyStore(app, spec.geminiAlias, spec.geminiFile, "Gemini key", spec.geminiAad),
        EncryptedApiKeyStore(app, spec.claudeAlias, spec.claudeFile, "Claude key", spec.claudeAad),
        EncryptedApiKeyStore(app, spec.customAlias, spec.customFile, "custom endpoints", spec.customAad)
    )

    @Suppress("UNCHECKED_CAST")
    private fun copy(from: SharedPreferences, to: SharedPreferences) {
        val editor = to.edit()
        from.all.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value as Set<String>)
            }
        }
        editor.commit()
    }
}
