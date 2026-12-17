package com.wynh.appapp.host

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatActivity
import com.wynh.appapp.ai.AppAiManager
import com.wynh.appapp.workspace.SubappRecord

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
    fun settingsCapabilities(context: Context, record: SubappRecord): HostSettingsCapabilities? = null

    /** Opens focused native AI provider settings over [activity] for [providerId]. */
    fun openProviderSettings(activity: AppCompatActivity, record: SubappRecord, providerId: String, onClosed: () -> Unit) {}

    /** Opens native notification and exact-alarm settings for [record] over [activity]. */
    fun openNotificationSettings(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) {}

    /** Opens native data-only JSON backup & restore for [record] over [activity]. */
    fun openBackupSettings(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) {}

    /** Opens native capability permissions for [record] over [activity]. */
    fun openPermissionsSettings(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) {}

    /** Syncs native dialog / system bar theme with the subapp's `"light"` / `"dark"` appearance. */
    fun onSubappThemeChanged(activity: AppCompatActivity, theme: String, followSystem: Boolean) {}

    /**
     * The launcher behind `hostSettings.exportData()`, `chooseRestore()` and `applyRestore()` for [activity],
     * or null when this host draws backup only in its own sheet.
     */
    fun dataBackupLauncher(activity: AppCompatActivity): com.wynh.appapp.workspace.SubappDataBackupLauncher? = null

    /** Updates drawn by the subapp over [activity] (`updates.review()` …, level 14), or null when this host has none. */
    fun subappUpdates(activity: AppCompatActivity, record: SubappRecord): com.wynh.appapp.updates.SubappUpdateApi? = null

    /**
     * The context native dialogs over [activity] are built with, carrying the subapp's current day/night choice.
     * An activity that handles uiMode itself can keep a stale theme after a local night-mode change.
     */
    fun dialogContext(activity: androidx.activity.ComponentActivity): android.content.Context = activity
}

/** The embedding app's host, or null in a process without one (for example plain unit tests). */
val Context.runtimeHost: RuntimeHost? get() = applicationContext as? RuntimeHost
