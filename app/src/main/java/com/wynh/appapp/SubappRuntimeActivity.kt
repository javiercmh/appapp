package com.wynh.appapp

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import com.wynh.appapp.runtime.RuntimeActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.wynh.appapp.updates.SubappAutoUpdateChecker
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappRepository
import com.wynh.appapp.workspace.WorkspaceActionController
import com.wynh.appapp.workspace.WorkspaceManager

/** Standalone document task bound to the app ID encoded in its launch URI. */
class SubappRuntimeActivity : RuntimeActivity() {
    private var webView: WebView? = null
    private var activeId: String? = null
    private var activeRecord: SubappRecord? = null
    private var autoUpdateChecker: SubappAutoUpdateChecker? = null
    override fun currentRuntimeWebView() = webView
    private var didInitialResume = false
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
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
            detachRuntime()
            webView?.destroy(); webView = null
            autoUpdateChecker?.clear(); autoUpdateChecker = null
            activeId?.let { SubappSessionRegistry.unregister(it, this) }
            activeRecord = null
            resetRuntimeAppearance()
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
        resetRuntimeAppearance()
        activeId?.let { SubappSessionRegistry.unregister(it, this) }
        detachRuntime()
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
        attachRuntime(web, record, manager) { ViewCompat.requestApplyInsets(root) }
        loadRuntime(web, record, manager)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) checker.onStart(record)
    }

    // A session's idle window runs only while its page is on screen (see AppAiManager.setTaskVisible).
    override fun onStart() {
        super.onStart()
        activeRecord?.let { autoUpdateChecker?.onStart(it) }
    }

    override fun onResume() {
        super.onResume()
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

    override val runtimeThemeResource get() = R.style.Theme_AppApp_Runtime

    override fun onRuntimeThemeChanged() {
        autoUpdateChecker?.applyTheme()
    }

    internal fun uiContext(themeResId: Int = runtimeThemeResource) = themedRuntimeContext(themeResId)

    /** From `updates.drawUpdates()`: for this session the page shows updates itself, so App²'s banner stays hidden. */
    internal fun pageDrawsUpdates() {
        runOnUiThread { autoUpdateChecker?.pageDrawsUpdates = true }
    }

    internal fun reloadSubapp() {
        runOnUiThread { webView?.reload() }
    }

    override fun onDestroy() {
        activeId?.let { SubappSessionRegistry.unregister(it, this) }
        super.onDestroy()
        webView?.destroy()
        webView = null
    }

    companion object {
        @androidx.annotation.VisibleForTesting
        fun insetsScript(top: Float, right: Float, bottom: Float, left: Float, imeVisible: Boolean) =
            RuntimeActivity.insetsScript(top, right, bottom, left, imeVisible)
    }
}
