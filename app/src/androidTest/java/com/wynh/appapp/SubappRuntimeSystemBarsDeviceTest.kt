package com.wynh.appapp

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.workspace.SubappRepository
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Status and navigation bar icon contrast follows the active subapp's light or dark theme. */
@RunWith(AndroidJUnit4::class)
class SubappRuntimeSystemBarsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun js(web: WebView, source: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { result = it; latch.countDown() } }
        assertTrue("JavaScript evaluation timed out", latch.await(10, TimeUnit.SECONDS))
        return result
    }

    private fun awaitSystemBars(scenario: ActivityScenario<SubappRuntimeActivity>, expectedLight: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10000
        var lastStatus = !expectedLight
        var lastNav = !expectedLight
        while (SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { activity ->
                val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
                lastStatus = controller.isAppearanceLightStatusBars
                lastNav = controller.isAppearanceLightNavigationBars
            }
            if (lastStatus == expectedLight && lastNav == expectedLight) return
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out waiting for light=$expectedLight (status=$lastStatus, nav=$lastNav)")
    }

    @Test fun themeColorMetaUpdatesSystemBarAppearance() {
        val context = instrumentation.targetContext
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            File(record.workspaceDir, "index.html").writeText(
                """<!doctype html>
                    <html>
                    <head>
                      <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
                      <meta name="theme-color" content="#090d16">
                    </head>
                    <body style="background:#090d16">Theme test</body>
                    </html>""".trimIndent()
            )
            val intent = Intent(context, SubappRuntimeActivity::class.java)
                .setData(Uri.parse("${BuildConfig.APP_LINK_SCHEME}://subapp/${record.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: WebView
                scenario.onActivity { web = findWeb(it.findViewById(android.R.id.content))!! }

                awaitSystemBars(scenario, expectedLight = false)

                js(web, "document.querySelector('meta[name=\"theme-color\"]').setAttribute('content', '#f4f7fb');")
                awaitSystemBars(scenario, expectedLight = true)

                js(web, "document.querySelector('meta[name=\"theme-color\"]').setAttribute('content', '#090d16');")
                awaitSystemBars(scenario, expectedLight = false)
            }
        } finally {
            repository.delete(record.id)
        }
    }

    @Test fun colorSchemeCssUpdatesSystemBarAppearanceWithoutThemeColorMeta() {
        val context = instrumentation.targetContext
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val record = repository.createStarter()
        try {
            File(record.workspaceDir, "index.html").writeText(
                """<!doctype html>
                    <html style="color-scheme: light">
                    <head>
                      <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
                    </head>
                    <body>Light scheme test</body>
                    </html>""".trimIndent()
            )
            val intent = Intent(context, SubappRuntimeActivity::class.java)
                .setData(Uri.parse("${BuildConfig.APP_LINK_SCHEME}://subapp/${record.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: WebView
                scenario.onActivity { web = findWeb(it.findViewById(android.R.id.content))!! }

                awaitSystemBars(scenario, expectedLight = true)

                js(web, "document.documentElement.style.colorScheme = 'dark';")
                awaitSystemBars(scenario, expectedLight = false)
            }
        } finally {
            repository.delete(record.id)
        }
    }

    private fun findWeb(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findWeb(view.getChildAt(index))?.let { return it }
        }
        return null
    }
}
