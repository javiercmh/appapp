package com.wynh.appapp.parity

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.ai.AiImage
import com.wynh.appapp.ai.AiProvider
import com.wynh.appapp.ai.AiProviderRegistry
import com.wynh.appapp.ai.network.InferenceRepository
import com.wynh.appapp.ai.network.ModelChoice
import com.wynh.appapp.host.runtimeHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The same public Starter Demo bridge calls against every Android host. */
abstract class StarterRuntimeParity {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    protected val context = instrumentation.targetContext
    protected abstract val supportsUpdates: Boolean
    protected abstract fun withStarter(block: (WebView) -> Unit)

    @Test
    fun starterBridge() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
        val manager = checkNotNull(context.runtimeHost).ai
        val before = manager.testRegistryFactory
        val fake = object : InferenceRepository {
            override suspend fun models() = listOf(ModelChoice("fake", "Fake"))
            override suspend fun check(model: String) = "ok"
            override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<AiImage>) =
                "fake:$input"
        }
        manager.testRegistryFactory = { _, _ ->
            AiProviderRegistry(listOf(AiProvider("chatgpt", "Fake", fake) { true }), "chatgpt")
        }
        try {
            withStarter { web ->
                await(web, "Boolean(window.AndroidStorage && document.readyState === 'complete')")
                evaluate(web, "import(location.origin+'/js/bridge.js').then(api => window.parity = api).catch(error => window.parityImportError = String(error)); true")
                await(web, "Boolean(window.parity || window.parityImportError)")
                assertEquals("null", evaluate(web, "window.parityImportError ?? null"))
                assertEquals(supportsUpdates.toString(), evaluate(web, "parity.host.capabilities().updates"))
                if (supportsUpdates) {
                    assertEquals("true", result(web, "parity.updates.status().then(value => value.review === true)"))
                }
                assertEquals("true", evaluate(web, "parity.writeFile('data/parity.json', '{}') && parity.readFile('data/parity.json') === '{}'"))
                assertEquals("true", evaluate(web, "parity.hasNotificationPermission() && AndroidStorage.showNotificationWithId(4911, 'Starter runtime', 'Parity check')"))
                evaluate(web, "AndroidStorage.cancelNotification(4911)")
                assertEquals("true", result(web, "parity.hostSettings.permissionState().then(state => state.notifications && typeof state.exactAlarms === 'boolean')"))
                assertEquals("true", result(web, "parity.hostSettings.setPermission('notifications', false).then(state => state.notifications && !state.reload)"))
                assertEquals("\"fake:starter\"", result(web, "parity.ai.start({model:'fake',input:'starter'}).then(id => parity.ai.wait(id))"))

                assertEquals("{\"launched\":true}", result(web, "parity.share.text({text:'Starter runtime'})"))
                awaitWindowChange()
                backToHost()

                evaluate(web, "window.parityResult = null; parity.save.text({name:'starter.txt',mimeType:'text/plain',content:'Parity'}).then(value => window.parityResult = value, error => window.parityResult = {error:error.code}); true")
                awaitWindowChange()
                backToHost()
                await(web, "window.parityResult !== null")
                assertEquals("true", evaluate(web, "window.parityResult.cancelled === true"))
            }
        } finally {
            instrumentation.runOnMainSync {
                manager.cancelAll()
                manager.testRegistryFactory = before
            }
        }
    }

    private fun result(web: WebView, expression: String): String {
        evaluate(web, "window.parityResult = null; ($expression).then(value => window.parityResult = value, error => window.parityResult = {error:error.code}); true")
        await(web, "window.parityResult !== null")
        return evaluate(web, "window.parityResult")
    }

    private fun evaluate(web: WebView, source: String): String {
        val done = CountDownLatch(1)
        var value = ""
        instrumentation.runOnMainSync { web.evaluateJavascript(source) { value = it; done.countDown() } }
        assertTrue("JavaScript evaluation timed out", done.await(10, TimeUnit.SECONDS))
        return value
    }

    private fun await(web: WebView, expression: String) = waitUntil(expression) { evaluate(web, expression) == "true" }

    private fun awaitWindowChange() = waitUntil("Android chooser") {
        instrumentation.uiAutomation.rootInActiveWindow?.packageName?.let { it != context.packageName } == true
    }

    /**
     * Closes the chooser or picker with one BACK. Its window is reported before it has input focus,
     * and a BACK sent in between can be lost. A second BACK could instead close the runtime.
     */
    private fun backToHost() {
        waitUntil("Android chooser focus") { inputFocus()?.let { "${context.packageName}/" !in it } == true }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").close()
        waitUntil("runtime activity foreground") { inputFocus()?.let { "${context.packageName}/" in it } == true }
    }

    /** The window that receives key events, or null while none does. */
    private fun inputFocus(): String? {
        SystemClock.sleep(400) // Each dumpsys is a new process; do not load a slow emulator with them.
        return ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys input"))
            .bufferedReader().use { it.readText() }
            .substringAfter("FocusedWindows:", "").lineSequence().drop(1).firstOrNull()
            ?.takeIf { "name=" in it }
    }

    private fun waitUntil(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out waiting for $label")
    }
}
