package com.wynh.appapp

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import com.wynh.appapp.bridge.NativeStorageBridge
import com.wynh.appapp.grants.SubappCapability
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.runtime.SubappWebViews
import com.wynh.appapp.runtime.SystemBarAppearance
import com.wynh.appapp.updates.SubappAutoUpdateChecker
import com.wynh.appapp.workspace.SubappDataBackupLauncher
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappRepository
import com.wynh.appapp.workspace.WorkspaceActionController
import com.wynh.appapp.workspace.WorkspaceManager

/** Standalone document task bound to the app ID encoded in its launch URI. */
class SubappRuntimeActivity : AppCompatActivity(), UpdatableSubappSession {
    private var runtimeSession: com.wynh.appapp.runtime.RuntimeSession? = null
    private var webView: WebView? = null
    private var activeId: String? = null
    private var activeRecord: SubappRecord? = null
    private var autoUpdateChecker: SubappAutoUpdateChecker? = null
    private var historyBackPending = false
    private var didInitialResume = false
    private var explicitThemeOverride = false
    private var activeDarkUi = true
    private var lastLightSystemBars = false
    internal val dataBackupLauncher = SubappDataBackupLauncher(this)
    internal var onPermissionUpdate: (() -> Unit)? = null
    internal val shareLauncher = com.wynh.appapp.share.ShareLauncher(this)
    internal val saveLauncher = com.wynh.appapp.saveas.SaveAsLauncher(this)
    private val runtimeChooser = com.wynh.appapp.runtime.RuntimeFileChooser(this) { message ->
        webView?.post { activeId?.let { id ->
            com.wynh.appapp.workspace.WorkspaceLog.append(applicationContext, java.io.File(filesDir, "subapps/$id/workspace"), message)
        } }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onPermissionUpdate?.invoke()
        val id = activeId ?: return@registerForActivityResult
        val totalGranted = granted && SubappGrants.isGranted(this, id, SubappCapability.NOTIFICATIONS)
        webView?.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('app2:notifperm',{detail:{granted:$totalGranted}}));",
            null
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleWebHistoryBack(webView)
            }
        })
        NativeStorageBridge.ensureNotificationChannel(this)
        com.wynh.appapp.runtime.WorkspaceOperationUi.bind(this) { completion ->
            if (completion.kind == WorkspaceActionController.Kind.UPDATED ||
                completion.kind == WorkspaceActionController.Kind.RESTORED
            ) {
                val id = activeId ?: return@bind
                val rec = SubappRepository(this).resolve(id) ?: return@bind
                activeRecord = rec
                updateTaskAppearance(WorkspaceManager(this, workspaceDir = rec.workspaceDir))
                autoUpdateChecker?.renderBanner(rec)
                webView?.evaluateJavascript("window.dispatchEvent(new Event('app2:updates'));", null)
            }
        }
        render(intent.data)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.data != Uri.parse("${com.wynh.appapp.BuildConfig.APP_LINK_SCHEME}://subapp/$activeId")) render(intent.data)
    }

    private fun render(uri: Uri?) {
        val id = uri?.lastPathSegment
        val record = id?.let { SubappRepository(this).resolve(it) }
        if (record == null) {
            runtimeSession?.close(); runtimeSession = null
            webView?.destroy(); webView = null
            autoUpdateChecker?.clear(); autoUpdateChecker = null
            activeId?.let { SubappSessionRegistry.unregister(it, this) }
            activeRecord = null
            applySystemBarAppearance(false)
            val content = layoutInflater.inflate(R.layout.activity_unavailable_subapp, null)
            setContentView(content)
            ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            ViewCompat.requestApplyInsets(content)
            content.findViewById<android.view.View>(R.id.open_your_apps).setOnClickListener {
                startActivity(Intent(this, SubappLibraryActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(SubappLibraryActivity.EXTRA_SHOW_YOUR_APPS, true)
                })
                finish()
            }
            activeId = null
            return
        }
        if (activeId == record.id && webView != null) return
        historyBackPending = false
        explicitThemeOverride = false
        activeId?.let { SubappSessionRegistry.unregister(it, this) }
        runtimeSession?.close()
        webView?.destroy()
        autoUpdateChecker?.clear()
        activeId = record.id
        activeRecord = record
        val manager = WorkspaceManager(this, workspaceDir = record.workspaceDir)
        updateTaskAppearance(manager)
        SubappSessionRegistry.register(record.id, this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val checker = SubappAutoUpdateChecker(
            activity = this,
            root = root,
            uiContextProvider = { uiContext() },
            onVisibilityChanged = { ViewCompat.requestApplyInsets(root) },
            notifyPageUpdates = {
                webView?.post { webView?.evaluateJavascript("window.dispatchEvent(new Event('app2:updates'));", null) }
            }
        )
        autoUpdateChecker = checker
        val web = SelectionAwareWebView(this)
        webView = web
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val density = resources.displayMetrics.density
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            checker.updateInsets(insets.left, insets.top, insets.right)
            val webTopPx = if (checker.isBannerVisible) 0 else insets.top
            web.evaluateJavascript(insetsScript(webTopPx / density, insets.right / density, insets.bottom / density,
                insets.left / density, windowInsets.isVisible(WindowInsetsCompat.Type.ime())), null)
            windowInsets
        }
        val log: (String) -> Unit = { com.wynh.appapp.workspace.WorkspaceLog.append(applicationContext, record.workspaceDir, it) }
        val bridge = NativeStorageBridge(
            this, record.id, record.workspaceDir,
            // Refusals and failures reach app.log; routine success lines would churn it on every save.
            onLogListener = { if (NativeStorageBridge.isProblemLine(it)) log(it) },
            onRequestNotificationPermission = { requestNotificationPermissionFromDialog() },
            onSetSelectionMenuSuppressed = { suppressed ->
                runOnUiThread { web.selectionMenuSuppressed = suppressed }
            }
        )
        runtimeSession = com.wynh.appapp.runtime.RuntimeSession(this, web, record, manager, bridge, runtimeChooser, shareLauncher, saveLauncher, log,
            WebSettings.LOAD_DEFAULT, ready = { view -> installWebHistoryTracking(view); ViewCompat.requestApplyInsets(root) })
        applySystemBarAppearance(false)
        SystemBarAppearance.install(web, SubappWebViews.origin(record.id)) { light ->
            if (webView === web) {
                if (!explicitThemeOverride) {
                    activeDarkUi = !light
                    val mode = if (light) AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES
                    if (delegate.localNightMode != mode) delegate.localNightMode = mode
                    checker.applyTheme()
                }
                applySystemBarAppearance(light)
            }
        }
        web.loadUrl(SubappWebViews.entryUrl(record.id, manager))
        NativeStorageBridge.reschedulePersistedAlarms(this, record.id)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) checker.onStart(record)
    }

    /** Android WebView does not consistently include History API entries in canGoBack(). */
    private fun installWebHistoryTracking(view: WebView?) {
        view?.evaluateJavascript(
            """(function(){if(window.__app2HistoryTracking)return;window.__app2HistoryTracking=true;window.__app2HistoryDepth=0;var original=history.pushState;history.pushState=function(){var value=original.apply(this,arguments);window.__app2HistoryDepth++;return value;};addEventListener('popstate',function(){window.__app2HistoryDepth=Math.max(0,window.__app2HistoryDepth-1);});})();""",
            null
        )
    }

    private fun handleWebHistoryBack(view: WebView?) {
        if (view == null || historyBackPending) return
        historyBackPending = true
        view.evaluateJavascript(
            "(function(){if((window.__app2HistoryDepth||0)>0){history.back();return true;}return false;})()"
        ) { result ->
            historyBackPending = false
            if (webView !== view || isFinishing || result == "true") return@evaluateJavascript
            if (view.canGoBack()) view.goBack()
            else finish()
        }
    }

    // A session's idle window runs only while its page is on screen (see AppAiManager.setTaskVisible).
    override fun onStart() {
        super.onStart()
        (application as? com.wynh.appapp.ai.AppAiApplication)?.ai?.setTaskVisible(taskId, true)
        activeRecord?.let { autoUpdateChecker?.onStart(it) }
    }

    override fun onStop() {
        (application as? com.wynh.appapp.ai.AppAiApplication)?.ai?.setTaskVisible(taskId, false)
        super.onStop()
    }

    override fun onResume() {
        runtimeSession?.resume()
        super.onResume()
        (application as? com.wynh.appapp.ai.AppAiApplication)?.ai?.setForeground(this, true)
        onPermissionUpdate?.invoke()
        activeRecord?.let { autoUpdateChecker?.renderBanner(it) }
        if (didInitialResume) {
            val id = activeId ?: return
            val data = intent.data
            val record = SubappRepository(this).resolve(id)
            if (data?.lastPathSegment == id && record != null) {
                updateTaskAppearance(WorkspaceManager(this, workspaceDir = record.workspaceDir))
            }
        }
        didInitialResume = true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (delegate.localNightMode == AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) {
            val osDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            activeDarkUi = osDark
            applySystemBarAppearance(!osDark)
        } else {
            applySystemBarAppearance(lastLightSystemBars)
        }
        autoUpdateChecker?.applyTheme()
    }

    internal fun uiContext(themeResId: Int = R.style.Theme_AppApp_Runtime): Context {
        val override = Configuration(resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (activeDarkUi) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(this, themeResId).apply {
            applyOverrideConfiguration(override)
        }
    }

    internal fun requestNotificationPermissionFromDialog() {
        if (Build.VERSION.SDK_INT >= 33) runOnUiThread {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** From `updates.drawUpdates()`: for this session the page shows updates itself, so App²'s banner stays hidden. */
    internal fun pageDrawsUpdates() {
        runOnUiThread { autoUpdateChecker?.pageDrawsUpdates = true }
    }

    internal fun reloadSubapp() {
        runOnUiThread { webView?.reload() }
    }

    internal fun applySubappTheme(theme: String, followSystem: Boolean) {
        runOnUiThread {
            explicitThemeOverride = true
            activeDarkUi = theme != "light"
            val mode = when {
                followSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                theme == "light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_YES
            }
            if (delegate.localNightMode != mode) delegate.localNightMode = mode
            applySystemBarAppearance(theme == "light")
            autoUpdateChecker?.applyTheme()
        }
    }

    override fun onPause() {
        runtimeSession?.pause()
        (application as? com.wynh.appapp.ai.AppAiApplication)?.ai?.setForeground(this, false)
        super.onPause()
    }

    private fun applySystemBarAppearance(light: Boolean) {
        lastLightSystemBars = light
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    private fun updateTaskAppearance(manager: WorkspaceManager) {
        val metadata = com.wynh.appapp.workspace.SubappMetadataLoader.load(manager.workspaceDir)
        val name = metadata.name.ifBlank { "App²" }
        title = name
        val taskIcon = metadata.icon
        setTaskDescription(android.app.ActivityManager.TaskDescription(name, taskIcon, 0xff263238.toInt()))
    }

    override fun pauseForUpdate() {
        runtimeSession?.suspendForOperation()
    }

    override fun resumeAfterUpdate() {
        runtimeSession?.resumeAfterOperation()
    }

    override fun onDestroy() {
        runtimeSession?.close()
        // Its page is destroyed with it: a session cannot continue, a running request can (see releaseTask).
        (application as? com.wynh.appapp.ai.AppAiApplication)?.ai?.let { if (isFinishing) it.cancelTask(taskId) else it.releaseTask(taskId) }
        activeId?.let { SubappSessionRegistry.unregister(it, this) }
        runtimeChooser.complete(null)
        webView?.destroy(); webView = null; super.onDestroy()
    }

    companion object {
        /**
         * Sets the `--app-inset-*` CSS properties (values in CSS px) and announces `app2:insets`.
         * Between two documents `document.documentElement` is null; the properties are then skipped
         * (the next page gets them on `ready`), but the keyboard state is still announced.
         */
        @androidx.annotation.VisibleForTesting
        fun insetsScript(top: Float, right: Float, bottom: Float, left: Float, imeVisible: Boolean): String {
            fun css(value: Float) = String.format(java.util.Locale.ROOT, "%.2fpx", value)
            return "(function(e){if(e){var s=e.style;" +
                "s.setProperty('--app-inset-top','${css(top)}');s.setProperty('--app-inset-right','${css(right)}');" +
                "s.setProperty('--app-inset-bottom','${css(bottom)}');s.setProperty('--app-inset-left','${css(left)}');}})" +
                "(document.documentElement);" +
                "window.dispatchEvent(new CustomEvent('app2:insets',{detail:{imeVisible:$imeVisible}}));"
        }
    }
}
