package com.wynh.appapp

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.workspace.SubappRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Inset updates that land between two documents must not throw and must still announce `app2:insets`. */
@RunWith(AndroidJUnit4::class)
class SubappRuntimeInsetsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun js(web: android.webkit.WebView, source: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { result = it; latch.countDown() } }
        assertTrue("JavaScript evaluation timed out", latch.await(10, TimeUnit.SECONDS))
        return result
    }

    private fun await(web: android.webkit.WebView, expression: String): String {
        val deadline = SystemClock.uptimeMillis() + 20000
        while (SystemClock.uptimeMillis() < deadline) {
            val value = js(web, expression)
            if (value != "null" && value != "false") return value
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out waiting for: $expression")
    }

    private fun awaitLog(log: File, from: Int, marker: String): String {
        val deadline = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < deadline) {
            val added = if (log.exists()) log.readText().drop(from) else ""
            if (marker in added) return added
            SystemClock.sleep(100)
        }
        throw AssertionError("app.log never recorded $marker")
    }

    @Test fun insetsBetweenDocumentsAreAnnouncedWithoutTypeError() {
        val context = instrumentation.targetContext
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            File(record.workspaceDir, "index.html").writeText(
                """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
                    <main>Insets</main>
                    <script>window.insetEvents=0;addEventListener('app2:insets',()=>window.insetEvents++);</script>""".trimIndent()
            )
            val log = File(record.workspaceDir, "app.log")
            val intent = Intent(context, SubappRuntimeActivity::class.java)
                .setData(Uri.parse("appapp://subapp/${record.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: android.webkit.WebView
                scenario.onActivity { web = findWeb(it.findViewById(android.R.id.content))!! }
                val insetSet = "document.documentElement.style.getPropertyValue('--app-inset-top') !== ''"
                await(web, insetSet)
                val logStart = if (log.exists()) log.readText().length else 0

                // Recreate the gap between two documents: no documentElement, page globals still alive.
                assertEquals("true", js(web, "window.insetEvents=0;document.removeChild(document.documentElement);document.documentElement===null"))
                scenario.onActivity { ViewCompat.requestApplyInsets(web.parent as View) }
                await(web, "window.insetEvents > 0")

                // A console line written after the inset update proves the log is current before checking it.
                js(web, "console.error('insets-probe')")
                val added = awaitLog(log, logStart, "insets-probe")
                assertFalse("Inset update logged an error: $added", "TypeError" in added)

                // The next document still receives the inset properties.
                js(web, "location.reload()")
                await(web, "document.documentElement !== null && document.readyState === 'complete' && $insetSet")
            }
        } finally {
            repository.delete(record.id)
        }
    }

    private fun findWeb(view: View): android.webkit.WebView? {
        if (view is android.webkit.WebView) return view
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) findWeb(view.getChildAt(index))?.let { return it }
        }
        return null
    }
}
