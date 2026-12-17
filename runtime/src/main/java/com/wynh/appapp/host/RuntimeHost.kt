package com.wynh.appapp.host

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatActivity
import com.wynh.appapp.ai.AppAiManager
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappDataBackup
import com.wynh.appapp.runtime.RuntimeActivity
import com.wynh.appapp.ai.network.ClaudeInferenceRepository
import com.wynh.appapp.ai.network.CustomEndpoint

/** Public provider metadata exposed to integrated subapp Settings (no credentials or account IDs). */
data class HostProviderStatus(
    val id: String,
    val name: String,
    val connected: Boolean,
    val enabled: Boolean = connected,
    val kind: String? = null,
    val canAdd: Boolean = false
)

/** Capabilities and device controls available from a subapp's own Settings screen. */
data class HostSettingsCapabilities(
    val providers: List<HostProviderStatus>,
    val active: String?,
    val aiGranted: Boolean,
    val notifications: Boolean,
    val backup: Boolean,
    val permissions: Boolean
)

/** Locally cached update status for a subapp (read without making network requests). */
data class SubappUpdateStatus(
    val version: String?,
    val availableVersion: String?,
    val hostAvailableVersion: String?,
    val autoCheck: Boolean,
    val linked: Boolean,
    val source: String?
)

/**
 * What the shared runtime needs from the app that embeds it (App², or a standalone app built
 * from one subapp). The embedding app's `Application` implements it; runtime code reaches it
 * through [Context.runtimeHost] instead of naming the app's own activities or BuildConfig.
 */
interface RuntimeHost {
    /** The process-wide AI request manager. */
    val ai: AppAiManager

    /** The bundled subapp ID in a standalone host. Library hosts run more than one app. */
    val fixedAppId: String? get() = null

    /** Scheme of `<scheme>://subapp/<id>` links (`appapp`, `appapp-dev`, ...). */
    val appLinkScheme: String

    /** Launcher icon used where a subapp has no icon of its own. */
    val appIconResource: Int

    /** Opens [subappId] in its standalone screen. Callers add their own flags. */
    fun subappIntent(context: Context, subappId: String): Intent

    /** Where a running request's notification returns to from [activity]; defaults to the standalone screen. */
    fun returnIntent(activity: Activity, subappId: String): Intent =
        subappIntent(activity, subappId).addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_RETAIN_IN_RECENTS)

    /** Whether pages get `window.AppUpdates` (native GitHub update review). */
    val supportsSubappUpdates: Boolean get() = false

    /** Opens the native update review for [record]; only called when [supportsSubappUpdates]. */
    fun openUpdateReview(activity: AppCompatActivity, record: SubappRecord) {}

    /** Opens the native update review for [record] and runs [onClosed] once the user finishes or cancels. */
    fun openUpdateReview(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) {
        openUpdateReview(activity, record)
    }

    /** Locally cached update summary for [record], or null when updates are unsupported. */
    fun updateStatus(context: Context, record: SubappRecord): SubappUpdateStatus? = null

    /** Whether pages may open the host's AI provider settings with `ai.openSettings()`. */
    val supportsAiSettings: Boolean get() = false

    /**
     * Shows the host's AI provider settings for [appId] over [activity]; only called when [supportsAiSettings].
     * [onClosed] runs once on the main thread when the user leaves that screen.
     */
    fun openAiSettings(activity: ComponentActivity, appId: String, onClosed: () -> Unit) {}

    /**
     * Provider kinds (`chatgpt`, `openrouter`, `gemini`, `claude`, `custom`) the page may manage with `ai.services`,
     * or null for all of them. A standalone app lists only what its own configuration allows.
     */
    fun allowedAiProviders(appId: String): Set<String>? = null

    /** Whether pages receive the unified `window.AppSettings` integrated-settings channel. */
    val supportsIntegratedSettings: Boolean get() = false

    /** Public status for `window.AppSettings` `action: "status"`. */
    fun settingsCapabilities(context: Context, record: SubappRecord): HostSettingsCapabilities? {
        if (!supportsIntegratedSettings) return null
        val allowed = allowedAiProviders(record.id)
        val appAi = ai.forApp(record.id)
        val builtIn = listOf(
            "chatgpt" to "ChatGPT",
            "openrouter" to "OpenRouter",
            "gemini" to "Gemini",
            ClaudeInferenceRepository.ID to ClaudeInferenceRepository.NAME
        ).filter { (id, _) -> allowed == null || id in allowed }.map { (id, name) ->
            val connected = appAi.registry.providers.firstOrNull { it.id == id }?.connected() == true
            HostProviderStatus(
                id = id,
                name = name,
                connected = connected,
                enabled = connected && appAi.isProviderEnabledForSubapps(id)
            )
        }
        val customSaved = appAi.customEndpoints.filter { allowed == null || "custom" in allowed }.map { endpoint ->
            val id = endpoint.providerId
            HostProviderStatus(
                id = id,
                name = appAi.customDisplayName(endpoint),
                connected = true,
                enabled = appAi.isProviderEnabledForSubapps(id),
                kind = "custom"
            )
        }
        val customAdd = if ((allowed == null || "custom" in allowed) && appAi.customEndpoints.size < CustomEndpoint.MAX_ENDPOINTS) {
            val addId = if (appAi.customEndpoint(CustomEndpoint.LEGACY_ID) == null) CustomEndpoint.LEGACY_ID else CustomEndpoint.NEW_ID
            listOf(
                HostProviderStatus(
                    id = addId,
                    name = CustomEndpoint.DEFAULT_NAME,
                    connected = false,
                    enabled = false,
                    kind = "custom",
                    canAdd = true
                )
            )
        } else emptyList()

        return HostSettingsCapabilities(
            providers = builtIn + customSaved + customAdd,
            active = appAi.exposure,
            aiGranted = true,
            notifications = true,
            backup = SubappDataBackup.hasSeedJsonFiles(record.workspaceDir),
            permissions = false
        )
    }

    /** Opens focused native AI provider settings over [activity] for [providerId]. */
    fun openProviderSettings(activity: AppCompatActivity, record: SubappRecord, providerId: String, onClosed: () -> Unit) {}

    /** Opens native notification and exact-alarm settings for [record] over [activity]. */
    fun openNotificationSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        onClosed: () -> Unit
    ) {
        try {
            activity.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, activity.packageName)
            )
        } catch (_: android.content.ActivityNotFoundException) {
            activity.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(android.net.Uri.fromParts("package", activity.packageName, null))
            )
        } finally {
            onClosed()
        }
    }

    /** Opens native data-only JSON backup & restore for [record] over [activity]. */
    fun openBackupSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        onClosed: () -> Unit
    ) {
        (activity as? RuntimeActivity)?.let {
            it.dataBackupLauncher.show(record, uiContext = it.runtimeDialogContext(), onClosed = onClosed)
        } ?: onClosed()
    }

    /** Opens native capability permissions for [record] over [activity]. */
    fun openPermissionsSettings(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) =
        openNotificationSettings(activity, record, onClosed)

    /** Syncs native dialog / system bar theme with the subapp's `"light"` / `"dark"` appearance. */
    fun onSubappThemeChanged(activity: AppCompatActivity, theme: String, followSystem: Boolean) {
        (activity as? RuntimeActivity)?.applySubappTheme(theme, followSystem)
    }

    /**
     * The launcher behind `hostSettings.exportData()`, `chooseRestore()` and `applyRestore()` for [activity],
     * or null when this host draws backup only in its own sheet.
     */
    fun dataBackupLauncher(activity: AppCompatActivity): com.wynh.appapp.workspace.SubappDataBackupLauncher? =
        (activity as? RuntimeActivity)?.dataBackupLauncher

    /** Updates drawn by the subapp over [activity] (`updates.review()` …, level 14), or null when this host has none. */
    fun subappUpdates(activity: AppCompatActivity, record: SubappRecord): com.wynh.appapp.updates.SubappUpdateApi? = null

    /**
     * The context native dialogs over [activity] are built with, carrying the subapp's current day/night choice.
     * An activity that handles uiMode itself can keep a stale theme after a local night-mode change.
     */
    fun dialogContext(activity: androidx.activity.ComponentActivity): android.content.Context =
        (activity as? RuntimeActivity)?.runtimeDialogContext() ?: activity
}

/** The embedding app's host, or null in a process without one (for example plain unit tests). */
val Context.runtimeHost: RuntimeHost? get() = applicationContext as? RuntimeHost
