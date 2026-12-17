package com.wynh.appapp.grants

import com.wynh.appapp.host.runtimeHost

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wynh.appapp.runtime.R
import com.wynh.appapp.bridge.NativeStorageBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Process-wide access to per-subapp capability grants, with the side effects of revocation.
 *
 * Grant lifecycle:
 * - Granted by a native dialog (first AI start, first notification use), the library's per-app
 *   Permissions dialog, or the subapp itself through `hostSettings.setPermission` (host level 14), which
 *   marks the app as managing its own permissions: App² then never asks for it again, and a capability it
 *   has not turned on simply fails.
 * - Revoked from the Permissions dialog. Revoking notifications cancels the subapp's posted
 *   notifications and scheduled alarms; revoking AI cancels its unfinished AI requests.
 * - Cleared when the subapp is deleted ([SubappRepository.delete]).
 * - Preserved by GitHub updates, including a publisher identity change the user explicitly accepts,
 *   and by failed updates and their recovery. An update never grants or revokes anything; a
 *   capability the user has not allowed stays off (AI and notifications ask on first use, Internet
 *   stays blocked until enabled in Permissions). ZIP installation and backup restore always create
 *   new IDs, which start without grants.
 */
object SubappGrants {
    private const val PREFS = "subapp_capability_grants"
    @Volatile private var instance: SubappGrantStore? = null

    fun store(context: Context): SubappGrantStore {
        val app = context.applicationContext
        val store = instance ?: synchronized(this) {
            instance ?: SubappGrantStore(PreferencesStorage(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))
                .also { instance = it }
        }
        if (!store.migrated()) migrate(app, store)
        return store
    }

    fun isGranted(context: Context, appId: String, capability: SubappCapability): Boolean =
        store(context).isGranted(appId, capability)

    fun setGranted(context: Context, appId: String, capability: SubappCapability, granted: Boolean) {
        if (store(context).set(appId, capability, granted) && !granted) onRevoked(context, appId, setOf(capability))
    }

    /** Deletion cleanup; the caller already cancels notifications and AI requests. */
    fun clear(context: Context, appId: String) {
        store(context).clear(appId)
        selfManaged(context).edit().remove(appId).apply()
    }

    private fun selfManaged(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("subapp_self_managed_permissions", Context.MODE_PRIVATE)

    /** True once the subapp has set a permission itself: it asks the user in its own interface, so App² does not. */
    fun managesOwnPermissions(context: Context, appId: String): Boolean = selfManaged(context).getBoolean(appId, false)

    /** `hostSettings.setPermission`: the subapp's own choice, made in its own interface. */
    fun setBySubapp(context: Context, appId: String, capability: SubappCapability, granted: Boolean) {
        selfManaged(context).edit().putBoolean(appId, true).apply()
        setGranted(context, appId, capability, granted)
    }

    private fun onRevoked(context: Context, appId: String, capabilities: Set<SubappCapability>) {
        if (SubappCapability.NOTIFICATIONS in capabilities) NativeStorageBridge.cancelAllForSubapp(context, appId)
        if (SubappCapability.AI in capabilities)
            context.runtimeHost?.ai?.cancelUnfinished(appId)
    }

    /**
     * Runs once the library exists (after the legacy single-workspace migration), so a legacy
     * workspace's migrated reminders are seen. Reads the index file directly to avoid taking the
     * repository lock from inside grant lookups.
     */
    private fun migrate(context: Context, store: SubappGrantStore) {
        val root = File(context.filesDir, "subapps")
        if (!File(root, "migration_complete").isFile) return
        val ids = try {
            val index = File(root, "index.json")
            val array = JSONArray(if (index.isFile) index.readText() else "[]")
            (0 until array.length()).map { array.getString(it) }
        } catch (_: Exception) { return }
        store.migrateExisting(ids) { NativeStorageBridge.hasPersistedAlarms(context, it) }
    }

    /** The subapp's own manifest name, shortened for dialogs. It is publisher-controlled text. */
    fun displayName(context: Context, appId: String): String {
        val name = runCatching {
            JSONObject(File(context.filesDir, "subapps/$appId/workspace/manifest.json").readText()).optString("name")
        }.getOrNull().orEmpty().replace(Regex("\\s+"), " ").trim()
        return if (name.isEmpty()) context.getString(R.string.library_untitled)
        else if (name.length > 60) name.take(60) + "…" else name
    }

    /**
     * Shows an Allow / Don't allow dialog and reports exactly once. Dismissal counts as Don't allow.
     * Reports false immediately when the activity cannot show a dialog.
     */
    /** The context for text shown over [activity]'s subapp: its language and theme where the host provides them. */
    fun uiContext(activity: Activity): Context =
        (activity as? androidx.activity.ComponentActivity)?.let { it.runtimeHost?.dialogContext(it) } ?: activity

    fun ask(activity: Activity, title: String, message: String, onResult: (Boolean) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) { onResult(false); return }
        var answered = false
        fun answer(value: Boolean) { if (!answered) { answered = true; onResult(value) } }
        val ui = uiContext(activity)
        try {
            MaterialAlertDialogBuilder(ui)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.permission_allow) { _, _ -> answer(true) }
                .setNegativeButton(R.string.permission_deny) { _, _ -> answer(false) }
                .setOnDismissListener { answer(false) }
                .show()
        } catch (_: Exception) { answer(false) }
    }

    private class PreferencesStorage(private val prefs: SharedPreferences) : GrantStorage {
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(values: Map<String, String?>) {
            val editor = prefs.edit()
            values.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putString(key, value) }
            check(editor.commit()) { "Could not save permissions" }
        }
    }
}
