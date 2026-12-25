package com.wynh.appapp.runtime

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.WindowInsetsControllerCompat
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import com.wynh.appapp.SelectionAwareWebView
import com.wynh.appapp.UpdatableSubappSession
import com.wynh.appapp.bridge.NativeStorageBridge
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.saveas.SaveAsLauncher
import com.wynh.appapp.share.ShareLauncher
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.WorkspaceLog
import com.wynh.appapp.workspace.WorkspaceManager
import androidx.appcompat.app.AppCompatActivity

/** Shared native screen behavior for hosts displaying a subapp. */
abstract class RuntimeActivity : AppCompatActivity(), UpdatableSubappSession {
    protected var runtimeSession: RuntimeSession? = null
        private set
    @androidx.annotation.VisibleForTesting
    val shareLauncher = ShareLauncher(this)
    protected val saveLauncher = SaveAsLauncher(this)
    val dataBackupLauncher = com.wynh.appapp.workspace.SubappDataBackupLauncher(this, ::bundledSeed)
    protected open fun bundledSeed(path: String): String? = null
    protected abstract val runtimeThemeResource: Int
    protected open fun onRuntimeThemeChanged() {}

    private var explicitThemeOverride = false
    private var activeDarkUi = true
    private var lastLightSystemBars = false
    private var notificationRequestPending = false
    private var lastNotificationState: Boolean? = null
    private var lastExactAlarmState: Boolean? = null

    private var runtimeRecord: SubappRecord? = null

    /**
     * Set by a screen that hands over to another instance before attaching a page. It may share that
     * instance's task, so finishing it must not end the task's AI requests.
     */
    protected var handedOver = false
    private val chooser = RuntimeFileChooser(this) { message ->
        currentRuntimeWebView()?.post { runtimeRecord?.let { WorkspaceLog.append(applicationContext, it.workspaceDir, message) } }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationRequestPending = false
        dispatchPermissionChanges(forceNotification = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleWebHistoryBack(currentRuntimeWebView())
        })
        NativeStorageBridge.ensureNotificationChannel(this)
    }

    protected fun attachRuntime(
        web: SelectionAwareWebView,
        record: SubappRecord,
        manager: WorkspaceManager,
        ready: (WebView) -> Unit
    ) {
        runtimeRecord = record
        val log: (String) -> Unit = { WorkspaceLog.append(applicationContext, record.workspaceDir, it) }
        val storage = NativeStorageBridge(
            this, record.id, record.workspaceDir,
            onLogListener = { if (NativeStorageBridge.isProblemLine(it)) log(it) },
            onRequestNotificationPermission = {
                if (Build.VERSION.SDK_INT >= 33) runOnUiThread {
                    if (!notificationRequestPending && currentRuntimeWebView() === web && !isFinishing && !isDestroyed &&
                        !NotificationManagerCompat.from(this).areNotificationsEnabled()) {
                        notificationRequestPending = true
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            },
            onSetSelectionMenuSuppressed = { suppressed ->
                runOnUiThread { web.selectionMenuSuppressed = suppressed }
            }
        )
        runtimeSession = RuntimeSession(
            this, web, record, manager, storage, chooser, shareLauncher, saveLauncher, log,
            WebSettings.LOAD_DEFAULT, ready = { view -> installWebHistoryTracking(view); ready(view) }
        )
    }

    protected fun resetRuntimeAppearance() {
        explicitThemeOverride = false
        activeDarkUi = true
        applySystemBarAppearance(false)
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
        onRuntimeThemeChanged()
    }

    fun runtimeDialogContext(): android.content.Context = themedRuntimeContext(runtimeThemeResource)

    protected fun themedRuntimeContext(themeResId: Int): android.content.Context {
        val override = Configuration(resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (activeDarkUi) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(this, themeResId).apply {
            applyOverrideConfiguration(override)
        }
    }

    fun applySubappTheme(theme: String, followSystem: Boolean) {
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
            onRuntimeThemeChanged()
        }
    }

    private fun applySystemBarAppearance(light: Boolean) {
        lastLightSystemBars = light
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    protected fun updateTaskAppearance(manager: WorkspaceManager) {
        val metadata = com.wynh.appapp.workspace.SubappMetadataLoader.load(manager.workspaceDir)
        val name = metadata.name.ifBlank { applicationInfo.loadLabel(packageManager).toString() }
        title = name
        val taskIcon = metadata.icon
        setTaskDescription(android.app.ActivityManager.TaskDescription(name, taskIcon, 0xff263238.toInt()))
    }

    protected fun loadRuntime(web: WebView, record: SubappRecord, manager: WorkspaceManager) {
        resetRuntimeAppearance()
        SystemBarAppearance.install(web, SubappWebViews.origin(record.id)) { light ->
            if (currentRuntimeWebView() === web && !explicitThemeOverride) {
                activeDarkUi = !light
                val mode = if (light) AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES
                if (delegate.localNightMode != mode) delegate.localNightMode = mode
                onRuntimeThemeChanged()
                applySystemBarAppearance(light)
            }
        }
        web.loadUrl(SubappWebViews.entryUrl(record.id, manager))
        NativeStorageBridge.reschedulePersistedAlarms(this, record.id)
    }

    protected fun detachRuntime() {
        runtimeSession?.close()
        runtimeSession = null
        runtimeRecord = null
        chooser.complete(null)
        resetWebHistoryBack()
    }

    private fun dispatchPermissionChanges(forceNotification: Boolean = false) {
        val notification = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val exact = NativeStorageBridge.canScheduleExact(this)
        val script = buildString {
            if (forceNotification || lastNotificationState?.let { it != notification } == true)
                append("window.dispatchEvent(new CustomEvent('app2:notifperm',{detail:{granted:$notification}}));")
            if (lastExactAlarmState?.let { it != exact } == true)
                append("window.dispatchEvent(new CustomEvent('app2:alarmperm',{detail:{granted:$exact}}));")
        }
        lastNotificationState = notification
        lastExactAlarmState = exact
        if (script.isNotEmpty()) currentRuntimeWebView()?.evaluateJavascript(script, null)
    }

    override fun onStart() {
        super.onStart()
        runtimeHost?.ai?.setTaskVisible(taskId, true)
    }

    override fun onStop() {
        runtimeHost?.ai?.setTaskVisible(taskId, false)
        super.onStop()
    }

    override fun onResume() {
        runtimeSession?.resume()
        super.onResume()
        runtimeHost?.ai?.setForeground(this, true)
        dispatchPermissionChanges()
    }

    override fun onPause() {
        runtimeSession?.pause()
        runtimeHost?.ai?.setForeground(this, false)
        super.onPause()
    }

    override fun pauseForUpdate() { runtimeSession?.suspendForOperation() }
    override fun resumeAfterUpdate() { runtimeSession?.resumeAfterOperation() }

    override fun onDestroy() {
        detachRuntime()
        if (!handedOver) runtimeHost?.ai?.let { if (isFinishing) it.cancelTask(taskId) else it.releaseTask(taskId) }
        super.onDestroy()
    }

    private var historyBackPending = false

    protected fun resetWebHistoryBack() { historyBackPending = false }

    protected abstract fun currentRuntimeWebView(): WebView?

    /** Android WebView does not consistently include History API entries in canGoBack(). */
    protected fun installWebHistoryTracking(view: WebView?) {
        view?.evaluateJavascript(
            """(function(){if(window.__app2HistoryTracking)return;window.__app2HistoryTracking=true;window.__app2HistoryDepth=0;var original=history.pushState;history.pushState=function(){var value=original.apply(this,arguments);window.__app2HistoryDepth++;return value;};addEventListener('popstate',function(){window.__app2HistoryDepth=Math.max(0,window.__app2HistoryDepth-1);});})();""",
            null
        )
    }

    protected fun handleWebHistoryBack(view: WebView?) {
        if (view == null || historyBackPending) return
        historyBackPending = true
        view.evaluateJavascript(
            "(function(){if((window.__app2HistoryDepth||0)>0){history.back();return true;}return false;})()"
        ) { result ->
            historyBackPending = false
            if (currentRuntimeWebView() !== view || isFinishing || result == "true") return@evaluateJavascript
            if (view.canGoBack()) view.goBack()
            else finish()
        }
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
