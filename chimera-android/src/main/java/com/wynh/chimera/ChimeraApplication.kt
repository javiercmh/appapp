package com.wynh.chimera

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import com.wynh.appapp.ai.AiCredentialSheet
import com.wynh.appapp.ai.AppAiManager
import com.wynh.appapp.host.RuntimeHost
import com.wynh.appapp.saveas.SaveAsStagingRoot
import com.wynh.appapp.share.ShareCache
import com.wynh.appapp.workspace.SubappRecord

class ChimeraApplication : Application(), RuntimeHost {
    override lateinit var ai: AppAiManager
        private set

    private val config by lazy(LazyThreadSafetyMode.PUBLICATION) { ChimeraConfig.load(this) }

    override val appLinkScheme: String get() = BuildConfig.APP_LINK_SCHEME
    override val appIconResource: Int get() = applicationInfo.icon

    override fun subappIntent(context: Context, subappId: String): Intent =
        Intent(context, ChimeraMainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("$appLinkScheme://subapp/$subappId"))

    /**
     * A chimera has one screen, so a running request's notification returns to it the way the app icon does.
     * The runtime's default opens a document task, which here is a second copy of the page beside the one
     * opened from the icon: both share the workspace, and only one can hold the AI session.
     */
    override fun returnIntent(activity: Activity, subappId: String): Intent =
        Intent(activity, ChimeraMainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override val fixedAppId get() = config.subappUuid
    override val supportsSubappUpdates get() = ChimeraUpdateHooks.available

    override fun updateStatus(context: Context, record: SubappRecord) =
        ChimeraUpdateHooks.status(context, record)

    override fun openUpdateReview(activity: AppCompatActivity, record: SubappRecord, onClosed: () -> Unit) =
        ChimeraUpdateHooks.open(activity, record, config.name, onClosed)

    override fun subappUpdates(activity: AppCompatActivity, record: SubappRecord): com.wynh.appapp.updates.SubappUpdateApi? =
        ChimeraUpdateHooks.api(activity, record)

    /** Every page gets `window.AppSettings`: the subapp draws its own settings. */
    override val supportsIntegratedSettings: Boolean get() = true

    override fun openProviderSettings(activity: AppCompatActivity, record: SubappRecord, providerId: String, onClosed: () -> Unit) {
        AiCredentialSheet.show(activity, ai.forApp(record.id), config.name, providerId, onClosed)
    }

    /** The providers chimera.json allows; `ai.services` lists and manages only these. */
    override fun allowedAiProviders(appId: String): Set<String>? =
        config.aiProviders.toSet()

    override fun onCreate() {
        super.onCreate()
        ai = AppAiManager(this)
        Thread({ runCatching { ShareCache.sweep(cacheDir) } }, "chimera-share-cache-sweep").start()
        Thread({ runCatching { SaveAsStagingRoot.of(this).sweep(startup = true) } }, "chimera-save-staging-sweep").start()
    }
}
