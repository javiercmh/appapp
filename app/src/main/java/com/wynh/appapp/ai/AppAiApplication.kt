package com.wynh.appapp.ai

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatActivity
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.R
import com.wynh.appapp.SubappRuntimeActivity
import com.wynh.appapp.host.RuntimeHost
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.settings.AppSettingsManager
import com.wynh.appapp.updates.SubappUpdateIndicators
import com.wynh.appapp.updates.UpdateController
import com.wynh.appapp.updates.WorkspaceUpdater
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

    override fun openProviderSettings(
        activity: AppCompatActivity,
        record: SubappRecord,
        providerId: String,
        onClosed: () -> Unit
    ) {
        AiSettingsController.showProviderDialog(activity, record.id, providerId, uiContext = uiContextOf(activity), onClosed = onClosed)
    }

    override fun subappUpdates(activity: AppCompatActivity, record: SubappRecord): com.wynh.appapp.updates.SubappUpdateApi =
        com.wynh.appapp.updates.BridgedSubappUpdates(activity, record)

    override fun onCreate() {
        super.onCreate()
        adoptSharedAiServices()
        // Set after the migration above, which needs the branch each copy was installed from.
        // App² Dev follows whichever branch each app was given; only new links default to dev there.
        WorkspaceUpdater.trackBranch = if (BuildConfig.BUILD_TYPE == "dev") null else WorkspaceUpdater.STABLE_BRANCH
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
