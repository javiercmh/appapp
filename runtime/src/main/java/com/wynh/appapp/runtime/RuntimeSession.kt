package com.wynh.appapp.runtime

import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wynh.appapp.runtime.R
import com.wynh.appapp.SelectionAwareWebView
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.ai.AiWebMessageBridge
import com.wynh.appapp.bridge.NativeStorageBridge
import com.wynh.appapp.settings.SettingsWebMessageBridge
import com.wynh.appapp.speech.SpeechSession
import com.wynh.appapp.translation.TranslationSession
import com.wynh.appapp.updates.UpdateWebMessageBridge
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.WorkspaceManager

/** Owns capability installation and lifecycle equally in preview and standalone execution. */
class RuntimeSession(
    private val activity: AppCompatActivity,
    private val web: SelectionAwareWebView,
    record: SubappRecord,
    manager: WorkspaceManager,
    val storage: NativeStorageBridge,
    private val chooser: RuntimeFileChooser,
    shareLauncher: com.wynh.appapp.share.ShareLauncher,
    saveLauncher: com.wynh.appapp.saveas.SaveAsLauncher,
    private val log: (String) -> Unit,
    cacheMode: Int,
    ready: (WebView) -> Unit,
    progress: (Int) -> Unit = {}
) {
    private val speech = SpeechSession(activity, web, record.id)
    private val share = com.wynh.appapp.share.ShareSession(activity, web, record.id, record.workspaceDir, shareLauncher)
    private val save = com.wynh.appapp.saveas.SaveAsSession(activity, web, record.id, record.workspaceDir, saveLauncher)
    private val translation = TranslationSession(activity, web, record.id)
    private var closed = false
    private var suspended = false
    private var webPaused = false
    private var reloadPending = false
    private var reloadAttempts = 0
    /**
     * A navigation by the outgoing page cancels a reload that has not started yet, such as the
     * `history.back()` of a sheet closing on the update's reply. Ask again until a new page starts.
     */
    private val retryReload = Runnable { if (!closed && !suspended && !webPaused && reloadPending) reload() }
    private fun reload() {
        web.removeCallbacks(retryReload)
        web.reload()
        if (++reloadAttempts < MAX_RELOAD_ATTEMPTS) web.postDelayed(retryReload, RELOAD_RETRY_MS)
    }
    init {
        SubappWebViews.configure(web, cacheMode)
        speech.install(); translation.install(); share.install(); save.install()
        SubappWebViews.installStorageBridge(web, record.id, storage, log)
        activity.runtimeHost?.ai?.let { AiWebMessageBridge(activity, web, record.id, activity.taskId, it).install() }
        SettingsWebMessageBridge(activity, web, record).install()
        UpdateWebMessageBridge(activity, web, record).install()
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                log("[${message.messageLevel()}] (line ${message.lineNumber()}) ${message.message()}"); return true
            }
            override fun onProgressChanged(view: WebView?, value: Int) { progress(value) }
            override fun onShowFileChooser(view: WebView?, callback: android.webkit.ValueCallback<Array<android.net.Uri>>?, params: FileChooserParams?): Boolean = chooser.open(callback, params)
        }
        web.webViewClient = object : SubappWebViewClient(activity, record.id, { manager }, log) {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                reloadPending = false; web.removeCallbacks(retryReload)
                chooser.complete(null); speech.pageChanged(); share.pageChanged(); save.pageChanged(); web.selectionMenuSuppressed = false; storage.pageStarted()
                // A new page cannot hold the previous page's session; a running request keeps running.
                activity.runtimeHost?.ai?.releaseTask(activity.taskId)
                super.onPageStarted(view, url, favicon)
            }
            override fun onPageFinished(view: WebView?, url: String?) { super.onPageFinished(view, url); if (!closed) ready(web) }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                log("[WebView Error] ${error?.description ?: "Request failed"}")
            }
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                close()
                // The page cannot continue its operation; a running request keeps running for a reloaded page.
                activity.runtimeHost?.ai?.releaseTask(activity.taskId)
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
                if (!activity.isFinishing && !activity.isDestroyed) MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.runtime_stopped_title).setMessage(R.string.runtime_stopped_message).setCancelable(false)
                    .setPositiveButton(R.string.runtime_reload) { _, _ -> activity.recreate() }.show()
                return true
            }
        }
    }
    fun pause() { if (!closed) { speech.pause(); translation.pause(); share.pause(); save.pause() } }

    /**
     * Called from the activity's onResume, before the lifecycle state reads RESUMED. It also
     * performs what a replacement finished while the activity was in the background.
     */
    fun resume() {
        if (closed || suspended) return
        if (webPaused) { web.onResume(); webPaused = false }
        speech.resume(); translation.resume(); share.resume(); save.resume()
        if (reloadPending) reload()
    }

    /** A workspace replacement is starting: stop the page, which can no longer write to the new generation. */
    fun suspendForOperation() { if (!closed) { suspended = true; pause(); web.onPause(); webPaused = true; web.visibility = View.INVISIBLE } }

    /**
     * The replacement ended: the page must reload. A foreground activity does so now; one that is
     * paused or stopped keeps its WebView paused, and speech and translation not foreground,
     * until its next onResume.
     */
    fun resumeAfterOperation() {
        if (closed) return
        suspended = false; reloadPending = true; reloadAttempts = 0; web.visibility = View.VISIBLE
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resume()
    }
    fun close() { if (!closed) { closed = true; web.removeCallbacks(retryReload); chooser.complete(null); speech.close(); translation.close(); share.close(); save.close() } }

    private companion object {
        const val RELOAD_RETRY_MS = 1000L
        const val MAX_RELOAD_ATTEMPTS = 4
    }
}
