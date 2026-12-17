package com.wynh.appapp.grants

import com.wynh.appapp.host.runtimeHost

import android.app.Activity
import android.content.Context
import com.wynh.appapp.runtime.R
import org.json.JSONObject
import java.io.File

/** Compatibility API for older hosts during the move to OS permissions. */
object SubappGrants {
    fun clearLegacyStorage(context: Context) {
        for (name in listOf("subapp_capability_grants", "subapp_self_managed_permissions")) {
            val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            if (preferences.all.isNotEmpty()) preferences.edit().clear().apply()
        }
    }

    fun isGranted(context: Context, appId: String, capability: SubappCapability): Boolean =
        when (capability) {
            SubappCapability.NOTIFICATIONS ->
                androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
            SubappCapability.NETWORK, SubappCapability.AI -> true
        }

    // Compatibility for hosts compiled against the old grant API.
    fun setGranted(context: Context, appId: String, capability: SubappCapability, granted: Boolean) = Unit

    /** The subapp's own manifest name, shortened for dialogs. It is publisher-controlled text. */
    fun displayName(context: Context, appId: String): String {
        val name = runCatching {
            JSONObject(File(context.filesDir, "subapps/$appId/workspace/manifest.json").readText()).optString("name")
        }.getOrNull().orEmpty().replace(Regex("\\s+"), " ").trim()
        return if (name.isEmpty()) context.getString(R.string.library_untitled)
        else if (name.length > 60) name.take(60) + "…" else name
    }

    /** The context for text shown over [activity]'s subapp: its language and theme where the host provides them. */
    fun uiContext(activity: Activity): Context =
        (activity as? androidx.activity.ComponentActivity)?.let { it.runtimeHost?.dialogContext(it) } ?: activity
}
