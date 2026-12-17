package com.wynh.chimera

import android.content.Context
import androidx.webkit.WebViewFeature
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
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

    override fun currentRuntimeWebView() = webView

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        config = ChimeraConfig.load(this)
        record = ChimeraBundleInstaller.ensureInstalled(this, config)
        manager = WorkspaceManager(this, workspaceDir = record.workspaceDir)

        setContentView(R.layout.activity_chimera_main)
        val root = findViewById<View>(R.id.chimera_root)
        val web = findViewById<SelectionAwareWebView>(R.id.chimera_web_view)
        val settingsButton = findViewById<ImageButton>(R.id.chimera_btn_settings)
        webView = web

        settingsButton.visibility = if (config.settingsEntry == "menu" || config.settingsEntry == "button") {
            View.VISIBLE
        } else {
            View.GONE
        }
        settingsButton.setOnClickListener { openSettings() }

        ChimeraUpdateHooks.onLaunch(this, record, config.name, root as android.widget.FrameLayout)
        WorkspaceOperationUi.bind(this)
        registerSettingsShortcut()
        updateTaskAppearance(manager)
        SubappSessionRegistry.register(record.id, this)

        val baseMargin = (8 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val density = resources.displayMetrics.density
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            web.evaluateJavascript(insetsScript(insets.top / density, insets.right / density,
                insets.bottom / density, insets.left / density, windowInsets.isVisible(WindowInsetsCompat.Type.ime())), null)
            (settingsButton.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = insets.top + baseMargin
                lp.marginEnd = insets.right + baseMargin
                settingsButton.layoutParams = lp
            }
            windowInsets
        }

        attachRuntime(web, record, manager) {
            if (pendingSettings) {
                pendingSettings = false
                showIntegratedSettings()
            }
            ViewCompat.requestApplyInsets(root)
        }
        if (config.settingsEntry == "integrated" &&
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            settingsButton.visibility = View.VISIBLE
        }
        loadRuntime(web, record, manager)

        if (shouldOpenSettings(intent)) {
            if (config.settingsEntry == "integrated" && settingsButton.visibility == View.GONE) pendingSettings = true
            else root.post { openSettings() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldOpenSettings(intent)) {
            if (config.settingsEntry == "integrated" && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                showIntegratedSettings()
            } else openSettings()
        }
    }

    private fun showIntegratedSettings() {
        webView?.evaluateJavascript(
            "window.app2OpenSettingsRequested=true;window.chimeraSettingsRequested=true;" +
                "window.dispatchEvent(new Event('app2:open-settings'));" +
                "window.dispatchEvent(new Event('lingomage:services'));",
            null
        )
    }

    private fun shouldOpenSettings(intent: Intent?): Boolean =
        intent?.action == ACTION_SETTINGS || intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true

    override val runtimeThemeResource get() = R.style.Theme_Chimera

    /** Settings belong to the app's own page: ask it to show them. */
    private fun openSettings() = showIntegratedSettings()

    private fun registerSettingsShortcut() {
        runCatching {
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
    }
}
