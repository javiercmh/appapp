package com.wynh.appapp.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.SubappRuntimeActivity
import com.wynh.appapp.workspace.SubappRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ClipboardDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun js(web: WebView, source: String): String {
        val latch = CountDownLatch(1); var result = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { result = it; latch.countDown() } }
        assertTrue(latch.await(10, TimeUnit.SECONDS)); return result
    }
    private fun await(web: WebView, source: String): String {
        val end = SystemClock.uptimeMillis() + 20000
        while (SystemClock.uptimeMillis() < end) {
            val result = js(web, source)
            if (result != "null" && result != "false") return result
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out: $source")
    }
    private fun web(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) web(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun starterBridgeReadsTheClipboard() {
        val repository = SubappRepository(context); repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            val intent = Intent(context, SubappRuntimeActivity::class.java).setData(Uri.parse("appapp://subapp/${record.id}"))
            ActivityScenario.launch<AppCompatActivity>(intent).use { scenario ->
                lateinit var web: WebView
                scenario.onActivity { web = web(it.findViewById(android.R.id.content))!! }
                await(web, "document.readyState === 'complete' && !!window.AndroidStorage")
                js(web, "import(location.origin+'/js/bridge.js').then(m=>window.testClipboard=m.clipboard)")
                await(web, "!!window.testClipboard")
                // Android hands the clipboard only to the focused window.
                val end = SystemClock.uptimeMillis() + 20000
                var focused = false
                while (!focused && SystemClock.uptimeMillis() < end) {
                    scenario.onActivity { focused = it.hasWindowFocus() }; SystemClock.sleep(100)
                }
                assertTrue(focused)
                instrumentation.runOnMainSync {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("test", "Erste Zeile\n二行目"))
                }
                assertEquals("true", js(web, "testClipboard.available"))
                js(web, "window.clip=null;testClipboard.readText().then(v=>clip=v,e=>clip='error '+e.code)")
                assertEquals("\"Erste Zeile\\n二行目\"", await(web, "window.clip"))
            }
        } finally { repository.delete(record.id) }
    }
}
