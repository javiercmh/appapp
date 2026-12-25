package com.wynh.chimera

import android.content.Intent
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ChimeraDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun js(web: WebView, source: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { result = it; latch.countDown() } }
        assertTrue("JavaScript evaluation timed out", latch.await(10, TimeUnit.SECONDS))
        return result
    }

    private fun await(web: WebView, expression: String): String {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            val value = js(web, expression)
            if (value != "null" && value != "false") return value
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out waiting for: $expression")
    }

    @Test
    fun launchesSubappDirectlyAndPersistsBridgeData() {
        val context = instrumentation.targetContext
        val config = ChimeraConfig.load(context)

        ActivityScenario.launch(ChimeraMainActivity::class.java).use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { activity ->
                web = activity.webView!!
            }
            assertEquals("true", await(web, "Boolean(window.AndroidStorage && document.readyState === 'complete')"))
            assertTrue(js(web, "window.location.origin").contains(config.subappUuid))

            // Write via bridge and verify persistence across activity recreation.
            assertEquals("true", js(web, """window.AndroidStorage.writeFile("data/chimera_test.json", JSON.stringify({saved: 42}))"""))
            scenario.recreate()
            scenario.onActivity { activity ->
                web = activity.webView!!
            }
            assertEquals("true", await(web, "Boolean(window.AndroidStorage)"))
            assertEquals("42", js(web, """JSON.parse(window.AndroidStorage.readFile("data/chimera_test.json")).saved"""))
            assertFalse(js(web, "window.AndroidStorage.readFile('manifest.json')").isEmpty())
        }
    }

    @Test
    fun settingsIntentAsksThePageForItsSettings() {
        val context = instrumentation.targetContext
        val intent = Intent(context, ChimeraMainActivity::class.java)
            .putExtra(ChimeraMainActivity.EXTRA_OPEN_SETTINGS, true)

        ActivityScenario.launch<ChimeraMainActivity>(intent).use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { web = it.webView!! }
            assertEquals("true", await(web, "Boolean(window.AppSettings && window.chimeraSettingsRequested)"))
        }
    }

    @Test
    fun requestNotificationReturnsToTheIconsTask() {
        ActivityScenario.launch(ChimeraMainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val intent = (activity.application as ChimeraApplication).returnIntent(activity, "any")
                // Data or a document flag would open a second copy of the page beside this one.
                assertEquals(Intent.ACTION_MAIN, intent.action)
                assertTrue(intent.hasCategory(Intent.CATEGORY_LAUNCHER))
                assertNull(intent.data)
                assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
            }
        }
    }
}
