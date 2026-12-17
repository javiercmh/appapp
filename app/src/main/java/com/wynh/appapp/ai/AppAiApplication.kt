package com.wynh.appapp.ai

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.R
import com.wynh.appapp.SubappNotificationsDialog
import com.wynh.appapp.SubappPermissionsDialog
import com.wynh.appapp.SubappRuntimeActivity
import com.wynh.appapp.ai.network.ClaudeInferenceRepository
import com.wynh.appapp.ai.network.CustomEndpoint
import com.wynh.appapp.grants.SubappCapability
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.host.HostProviderStatus
import com.wynh.appapp.host.HostSettingsCapabilities
import com.wynh.appapp.host.RuntimeHost
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.settings.AppSettingsManager
import com.wynh.appapp.updates.SubappUpdateIndicators
import com.wynh.appapp.updates.UpdateController
import com.wynh.appapp.updates.WorkspaceUpdater
import com.wynh.appapp.workspace.SubappDataBackup
import com.wynh.appapp.workspace.SubappRecord

class AppAiApplication : Application(), RuntimeHost {
    override lateinit var ai: AppAiManager
        private set

    override val appLinkScheme: String get() = BuildConfig.APP_LINK_SCHEME
    override val appIconResource: Int get() = R.mipmap.ic_launcher_round

    override fun subappIntent(context: Context, subappId: String): Intent =
        Intent(context, SubappRuntimeActivity::class.java).setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("$appLinkScheme://subapp/$subappId"))

    override val supportsSubappUpdates: Boolean get() = true

    override fun openUpdateReview(activity: AppCompatActivity, record: SubappRecord) =
        openUpdateReview(activity, record) {}

    private fun uiContextOf(activity: AppCompatActivity): Context =
        (activity as? SubappRuntimeActivity)?.uiContext() ?: activity

    override fun openUpdateReview(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) =
        UpdateController(activity, record, uiContext = uiContextOf(activity), onClosed = onClosed).open()

    override fun updateStatus(context: Context, record: SubappRecord): SubappUpdateStatus {
        val updater = WorkspaceUpdater(record.directory)
        val installed = updater.installed()
        val available = SubappUpdateIndicators.of(context).available(record)
        val settings = AppSettingsManager(context)
        val devBuild = BuildConfig.BUILD_TYPE == "dev"
        val hostAvailable = settings.cachedHostUpdate()?.takeIf {
            runCatching { it.isNewer(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), devBuild) }.getOrDefault(false)
        }?.version
        return SubappUpdateStatus(
            version = updater.currentVersion(),
            availableVersion = available?.version,
            hostAvailableVersion = hostAvailable,
            autoCheck = settings.autoCheckUpdates,
            linked = installed != null,
            source = installed?.source?.display
        )
    }

    override val supportsAiSettings: Boolean get() = true

    override fun openAiSettings(activity: ComponentActivity, appId: String, onClosed: () -> Unit) =
        AiSettingsScreen.show(
            activity = activity,
            appId = appId,
            uiContext = (activity as? AppCompatActivity)?.let(::uiContextOf) ?: activity,
            onClosed = onClosed
        )

    override val supportsIntegratedSettings: Boolean get() = true

    override fun settingsCapabilities(context: Context, record: SubappRecord): HostSettingsCapabilities {
        val appAi = ai.forApp(record.id)
        val builtIn = listOf(
            "chatgpt" to "ChatGPT",
            "openrouter" to "OpenRouter",
            "gemini" to "Gemini",
            ClaudeInferenceRepository.ID to ClaudeInferenceRepository.NAME
        ).map { (id, name) ->
            val connected = appAi.registry.providers.firstOrNull { it.id == id }?.connected() == true
            HostProviderStatus(
                id = id,
                name = name,
                connected = connected,
                enabled = connected && appAi.isProviderEnabledForSubapps(id)
            )
        }
        val customSaved = appAi.customEndpoints.map { endpoint ->
            val id = endpoint.providerId
            HostProviderStatus(
                id = id,
                name = appAi.customDisplayName(endpoint),
                connected = true,
                enabled = appAi.isProviderEnabledForSubapps(id),
                kind = "custom"
            )
        }
        val customAdd = if (appAi.customEndpoints.size < CustomEndpoint.MAX_ENDPOINTS) {
            val addId = if (appAi.customEndpoint(CustomEndpoint.LEGACY_ID) == null) CustomEndpoint.LEGACY_ID else AiSettingsController.CUSTOM_ADD_ID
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
            aiGranted = SubappGrants.isGranted(context, record.id, SubappCapability.AI),
            notifications = true,
            backup = SubappDataBackup.hasSeedJsonFiles(record.workspaceDir),
            permissions = true
        )
    }

    override fun openProviderSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        providerId: String,
        onClosed: () -> Unit
    ) {
        AiSettingsController.showProviderDialog(activity, record.id, providerId, uiContext = uiContextOf(activity)) {
            AiWebMessageBridge.offerAiPermissionIfNeeded(activity, record.id, ai) {
                onClosed()
            }
        }
    }

    override fun openNotificationSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        onClosed: () -> Unit
    ) {
        val runtime = activity as? SubappRuntimeActivity
        SubappNotificationsDialog.show(
            activity = activity,
            record = record,
            onRequestNotificationPermission = { runtime?.requestNotificationPermissionFromDialog() },
            onPermissionCallbackRegistrar = { callback -> runtime?.onPermissionUpdate = callback },
            uiContext = uiContextOf(activity),
            onClosed = onClosed
        )
    }

    override fun openBackupSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        onClosed: () -> Unit
    ) {
        (activity as? SubappRuntimeActivity)?.let {
            it.dataBackupLauncher.show(record, uiContext = it.uiContext(), onClosed = onClosed)
        } ?: onClosed()
    }

    override fun openPermissionsSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        onClosed: () -> Unit
    ) {
        val runtime = activity as? SubappRuntimeActivity
        val name = SubappGrants.displayName(activity, record.id)
        val notificationsAllowed = NotificationManagerCompat.from(activity).areNotificationsEnabled()
        SubappPermissionsDialog.show(
            activity = activity,
            record = record,
            name = name,
            notificationsAllowed = notificationsAllowed,
            fromRuntime = runtime != null,
            onNetworkChanged = runtime?.let { { it.reloadSubapp() } },
            uiContext = uiContextOf(activity),
            onClosed = onClosed
        )
    }

    override fun onSubappThemeChanged(activity: AppCompatActivity, theme: String, followSystem: Boolean) {
        (activity as? SubappRuntimeActivity)?.applySubappTheme(theme, followSystem)
    }

    override fun subappUpdates(activity: AppCompatActivity, record: SubappRecord): com.wynh.appapp.updates.SubappUpdateApi =
        com.wynh.appapp.updates.BridgedSubappUpdates(activity, record)

    override fun dataBackupLauncher(activity: AppCompatActivity): com.wynh.appapp.workspace.SubappDataBackupLauncher? =
        (activity as? SubappRuntimeActivity)?.dataBackupLauncher

    override fun dialogContext(activity: androidx.activity.ComponentActivity): android.content.Context =
        (activity as? SubappRuntimeActivity)?.uiContext() ?: activity

    override fun onCreate() {
        super.onCreate()
        adoptSharedAiServices()
        ai = AppAiManager(this)
        Thread({ runCatching { com.wynh.appapp.share.ShareCache.sweep(cacheDir) } }, "share-cache-sweep").start()
        // At process start no save write or staging job of this process exists: interrupted ones are unknown and discarded.
        Thread({ runCatching { com.wynh.appapp.saveas.SaveAsStagingRoot.of(this).sweep(startup = true) } }, "save-staging-sweep").start()
        // No review or update of this new process owns a staged download yet, so any left are orphans.
        Thread({ runCatching { com.wynh.appapp.updates.GitHubUpdateDownloader.sweepStaged(cacheDir) } }, "update-cache-sweep").start()
    }

    /**
     * Before 1.17.0 App² kept one set of AI services for every app. LingoMage was the only app
     * using them, so it inherits them (the copy that follows its main branch first); other apps start
     * empty. Runs before [AppAiManager] opens any app's services; does nothing once they are moved.
     */
    private fun adoptSharedAiServices() {
        runCatching {
            if (!LegacyAiServices.present(this)) return
            val target = com.wynh.appapp.workspace.SubappRepository(this).list()
                .mapNotNull { record -> WorkspaceUpdater(record.directory).installed()?.let { record to it } }
                .filter { (_, installed) -> installed.appId == SHARED_AI_SERVICES_HEIR }
                .sortedByDescending { (_, installed) -> installed.source.branch == "main" }
                .firstOrNull()?.first ?: return
            LegacyAiServices.moveTo(this, target.id)
        }
    }

    private companion object {
        const val SHARED_AI_SERVICES_HEIR = "com.wynh.lingomage"
    }
}
