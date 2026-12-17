package com.wynh.appapp.runtime

import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity

/** Shared native screen behavior for hosts displaying a subapp. */
abstract class RuntimeActivity : AppCompatActivity() {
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
}
