package com.wynh.chimera

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.annotation.VisibleForTesting
import com.wynh.appapp.SelectionAwareWebView
import com.wynh.appapp.runtime.RuntimeActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.wynh.appapp.SubappSessionRegistry
import com.wynh.appapp.runtime.WorkspaceOperationUi
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.WorkspaceManager
import java.lang.ref.WeakReference

class ChimeraMainActivity : RuntimeActivity() {
    private lateinit var config: ChimeraConfig
    private lateinit var record: SubappRecord
    private lateinit var manager: WorkspaceManager
    @VisibleForTesting
    internal var webView: SelectionAwareWebView? = null
        private set

    override fun bundledSeed(path: String): String? =
        runCatching { assets.open("subapp/$path").bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrNull()

    internal var pageDrawsUpdates = false
    internal var hideUpdateBanner: (() -> Unit)? = null
    private var pendingSettings = false
    private var pageReady = false

    override fun currentRuntimeWebView() = webView

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        // Before anything touches the workspace: an open page may be using it.
        if (handOver()) return
        liveInstance = WeakReference(this)

        config = ChimeraConfig.load(this)
        record = ChimeraBundleInstaller.ensureInstalled(this, config)
        manager = WorkspaceManager(this, workspaceDir = record.workspaceDir)

        setContentView(R.layout.activity_chimera_main)
        val root = findViewById<View>(R.id.chimera_root)
        val web = findViewById<SelectionAwareWebView>(R.id.chimera_web_view)
        webView = web

        ChimeraUpdateHooks.onLaunch(this, record, config.name, root as android.widget.FrameLayout)
        WorkspaceOperationUi.bind(this)
        registerSettingsShortcut()
        updateTaskAppearance(manager)
        SubappSessionRegistry.register(record.id, this)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val density = resources.displayMetrics.density
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            web.evaluateJavascript(insetsScript(insets.top / density, insets.right / density,
                insets.bottom / density, insets.left / density, windowInsets.isVisible(WindowInsetsCompat.Type.ime())), null)
            windowInsets
        }

        attachRuntime(web, record, manager) {
            pageReady = true
            if (pendingSettings) {
                pendingSettings = false
                showIntegratedSettings()
            }
            ViewCompat.requestApplyInsets(root)
        }
        loadRuntime(web, record, manager)

        if (shouldOpenSettings(intent)) pendingSettings = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldOpenSettings(intent)) openSettings()
    }

    private fun openSettings() {
        if (pageReady) showIntegratedSettings() else pendingSettings = true
    }

    /**
     * A chimera shows its page in one place. Two copies share the workspace and overwrite each other's
     * changes, and only one can hold the AI session. An intent that would open a second copy (a document
     * or new-task flag, an old Recents entry) is passed on to the open one instead.
     */
    private fun handOver(): Boolean {
        val live = liveInstance?.get()?.takeUnless { it === this || it.isFinishing || it.isDestroyed }
        if (live == null) {
            // A link from another app can start the page inside that app's task, where the app icon
            // could not return to it. Move it to the chimera's own task.
            if (isTaskRoot || intent.getBooleanExtra(EXTRA_IN_OWN_TASK, false)) return false
            handedOver = true
            // Finish first: singleTop would hand the intent back to this instance while it counts as the top one.
            finish()
            startActivity(Intent(intent).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_IN_OWN_TASK, true))
            return true
        }
        val otherTask = live.taskId != taskId
        if (otherTask) {
            // Android offers no way to reach a task it does not list; open a page rather than do nothing.
            val task = getSystemService(ActivityManager::class.java).appTasks
                .firstOrNull { it.idOrNull() == live.taskId } ?: return false
            task.moveToFront()
        }
        handedOver = true
        if (shouldOpenSettings(intent)) live.openSettings()
        if (otherTask && isTaskRoot) finishAndRemoveTask() else finish()
        return true
    }

    @Suppress("DEPRECATION")
    private fun ActivityManager.AppTask.idOrNull(): Int? = runCatching {
        taskInfo?.let { if (Build.VERSION.SDK_INT >= 29) it.taskId else it.id }
    }.getOrNull()

    /** Settings belong to the app's own page: ask it to show them. */
    private fun showIntegratedSettings() {
        webView?.evaluateJavascript(
            "window.app2OpenSettingsRequested=true;window.chimeraSettingsRequested=true;" +
                "window.dispatchEvent(new Event('app2:open-settings'));",
            null
        )
    }

    private fun shouldOpenSettings(intent: Intent?): Boolean =
        intent?.action == ACTION_SETTINGS || intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true

    override val runtimeThemeResource get() = R.style.Theme_Chimera

    private fun registerSettingsShortcut() {
        runCatching {
            if (config.settingsEntry == "none") {
                ShortcutManagerCompat.removeAllDynamicShortcuts(this)
                return
            }
            val shortcut = ShortcutInfoCompat.Builder(this, "chimera_settings")
                .setShortLabel(getString(R.string.chimera_settings_shortcut_short))
                .setLongLabel(getString(R.string.chimera_settings_shortcut_long))
                .setIcon(IconCompat.createWithResource(this, R.drawable.ic_settings))
                .setIntent(Intent(this, ChimeraMainActivity::class.java).setAction(ACTION_SETTINGS))
                .build()
            ShortcutManagerCompat.setDynamicShortcuts(this, listOf(shortcut))
        }
    }

    override fun onDestroy() {
        if (::record.isInitialized) SubappSessionRegistry.unregister(record.id, this)
        super.onDestroy()
        webView?.destroy()
        webView = null
    }

    companion object {
        const val ACTION_SETTINGS = "com.wynh.chimera.ACTION_SETTINGS"
        const val EXTRA_OPEN_SETTINGS = "open_settings"
        private const val EXTRA_IN_OWN_TASK = "com.wynh.chimera.IN_OWN_TASK"

        /** The one instance that shows the page. */
        @VisibleForTesting
        internal var liveInstance: WeakReference<ChimeraMainActivity>? = null
            private set
    }
}
