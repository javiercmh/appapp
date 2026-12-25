package com.wynh.chimera

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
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
import com.wynh.appapp.ai.AiImage
import com.wynh.appapp.ai.AiProvider
import com.wynh.appapp.ai.AiProviderRegistry
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.InferenceRepository
import com.wynh.appapp.ai.network.ModelChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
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

    /** Waits for a second copy of the page to be created by [launch] and closed again. */
    private fun launchSecondCopy(launch: () -> Unit) {
        val monitor = instrumentation.addMonitor(ChimeraMainActivity::class.java.name, null, false)
        try {
            launch()
            val copy = monitor.waitForActivityWithTimeout(10_000)
            assertNotNull("No second instance was created", copy)
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (!copy.isDestroyed && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
            assertTrue("The second instance stayed open", copy.isDestroyed)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test
    fun aDocumentLaunchReturnsToTheOpenPage() {
        val context = instrumentation.targetContext
        ActivityScenario.launch(ChimeraMainActivity::class.java).use { scenario ->
            lateinit var first: ChimeraMainActivity
            scenario.onActivity { first = it }
            val web = first.webView!!
            await(web, "Boolean(window.AppSettings && document.readyState === 'complete')")
            js(web, "window.firstPage = true")

            // The flags of a pinned App² style shortcut or a notification's default intent.
            val again = (context.applicationContext as ChimeraApplication).subappIntent(context, "any")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                    Intent.FLAG_ACTIVITY_RETAIN_IN_RECENTS)
                .putExtra(ChimeraMainActivity.EXTRA_OPEN_SETTINGS, true)
            // While the page is on screen Android hands the intent to it; a second copy needs it in the background.
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            SystemClock.sleep(2_000)
            launchSecondCopy { context.startActivity(again) }

            assertSame(first, ChimeraMainActivity.liveInstance?.get())
            assertEquals("true", await(web, "Boolean(window.firstPage && window.chimeraSettingsRequested)"))
            val tasks = context.getSystemService(ActivityManager::class.java).appTasks
                .count { it.taskInfo?.baseIntent?.component?.className == ChimeraMainActivity::class.java.name }
            assertEquals(1, tasks)
        }
    }

    /** A second copy above a file picker shares the page's task; closing it must leave that task's AI work alone. */
    @Test
    fun aSecondCopyInTheSameTaskKeepsTheAiSession() {
        val context = instrumentation.targetContext
        val ai = (context.applicationContext as ChimeraApplication).ai
        val appId = ChimeraConfig.load(context).subappUuid
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
        ai.testRegistryFactory = { _, scope ->
            AiProviderRegistry(
                listOf(AiProvider("chatgpt", "Fake", IdleProvider) { true }), "chatgpt",
                allowedModels = scope::allowedModels, providerEnabled = scope::isProviderEnabledForSubapps
            )
        }
        try {
            ActivityScenario.launch(ChimeraMainActivity::class.java).use { scenario ->
                lateinit var first: ChimeraMainActivity
                scenario.onActivity { first = it }
                await(first.webView!!, "Boolean(window.AppSettings && document.readyState === 'complete')")
                val begun = CompletableFuture<Pair<String?, ApiFailure?>>()
                instrumentation.runOnMainSync {
                    ai.beginSession(appId, first.taskId, "chatgpt", "fake", "Working", null, true, null) { id, failure ->
                        begun.complete(id to failure)
                    }
                }
                val (session, failure) = begun.get(15, TimeUnit.SECONDS)
                assertNotNull(failure?.userMessage, session)

                instrumentation.runOnMainSync {
                    first.startActivity(Intent(Intent.ACTION_GET_CONTENT).setType("*/*"))
                }
                SystemClock.sleep(1_000)
                val again = (first.application as ChimeraApplication).subappIntent(first, appId)
                launchSecondCopy { instrumentation.runOnMainSync { first.startActivity(again) } }

                var live: String? = null
                instrumentation.runOnMainSync { live = ai.liveSessionId(appId) }
                assertEquals(session, live)
                assertSame(first, ChimeraMainActivity.liveInstance?.get())
                instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
        } finally {
            instrumentation.runOnMainSync { ai.cancelAll() }
            ai.testRegistryFactory = null
        }
    }

    private fun home() {
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        SystemClock.sleep(2_000)
    }

    /** What the launcher sends for a tap on the app icon. */
    private fun tapIcon() {
        val context = instrumentation.targetContext
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        SystemClock.sleep(2_000)
    }

    private fun foregroundPackage() = instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()

    private fun topOfTask(page: ChimeraMainActivity) = instrumentation.targetContext
        .getSystemService(ActivityManager::class.java).appTasks
        .mapNotNull { it.taskInfo }.firstOrNull { it.taskId == page.taskId }?.topActivity?.className

    /** Tasks left by an earlier test would answer the icon tap instead of the one under test. */
    private fun removeTasks() {
        val manager = instrumentation.targetContext.getSystemService(ActivityManager::class.java)
        instrumentation.runOnMainSync { manager.appTasks.forEach { it.finishAndRemoveTask() } }
        SystemClock.sleep(2_000)
    }

    @Test
    fun theIconKeepsAFilePickerOpenAboveThePage() {
        removeTasks()
        ActivityScenario.launch(ChimeraMainActivity::class.java).use { scenario ->
            lateinit var first: ChimeraMainActivity
            scenario.onActivity { first = it }
            await(first.webView!!, "Boolean(window.AppSettings && document.readyState === 'complete')")
            instrumentation.runOnMainSync {
                first.startActivity(Intent(Intent.ACTION_GET_CONTENT).setType("*/*"))
            }
            SystemClock.sleep(2_000)
            assertNotEquals(ChimeraMainActivity::class.java.name, topOfTask(first))

            home()
            tapIcon()

            assertNotEquals(ChimeraMainActivity::class.java.name, topOfTask(first))
            assertNotEquals(first.packageName, foregroundPackage())
            assertSame(first, ChimeraMainActivity.liveInstance?.get())
            assertFalse(first.isDestroyed)
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    @Test
    fun aLinkOpenedInsideAnotherAppsTaskMovesToTheChimerasTask() {
        val context = instrumentation.targetContext
        removeTasks()
        context.startActivity(Intent()
            .setClassName(instrumentation.context.packageName, "com.wynh.chimera.LinkCallerActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("target", context.packageName)
            .putExtra("link", "${(context.applicationContext as ChimeraApplication).appLinkScheme}://subapp/any"))

        fun current() = ChimeraMainActivity.liveInstance?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (current()?.isTaskRoot != true && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val page = current() ?: throw AssertionError("The link opened no page")
        try {
            assertTrue("The page stayed in the caller's task", page.isTaskRoot)
            await(page.webView!!, "Boolean(window.AppSettings && document.readyState === 'complete')")
            home()
            tapIcon()
            assertSame(page, current())
            assertEquals(context.packageName, foregroundPackage())
        } finally {
            removeTasks()
        }
    }

    private object IdleProvider : InferenceRepository {
        override suspend fun models() = listOf(ModelChoice("fake", "Fake"))
        override suspend fun check(model: String) = "ok"
        override suspend fun generate(
            model: String, instructions: String, input: String, effort: String?, images: List<AiImage>
        ): String = "ok"
    }
}

