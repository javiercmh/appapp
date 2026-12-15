package com.wynh.appapp.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.R
import com.wynh.appapp.SubappLibraryActivity
import com.wynh.appapp.SubappRuntimeActivity
import com.wynh.appapp.ai.auth.AuthPhase
import com.wynh.appapp.ai.network.InferenceRepository
import com.wynh.appapp.ai.network.ModelChoice
import com.wynh.appapp.grants.SubappCapability
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class AiSubappIsolationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as AppAiApplication
    private val manager get() = app.ai
    private val repository by lazy { SubappRepository(context).also { it.ensureMigrated() } }
    private val createdIds = mutableListOf<String>()

    @After
    fun tearDown() {
        manager.testRegistryFactory = null
        instrumentation.runOnMainSync { manager.cancelAll() }
        val end = SystemClock.uptimeMillis() + 10_000
        while (AiRequestService.isRunning() && SystemClock.uptimeMillis() < end) SystemClock.sleep(50)
        createdIds.forEach { runCatching { repository.delete(it) } }
    }

    private fun newApp(name: String): SubappRecord = repository.createStarter().also { record ->
        createdIds += record.id
        File(record.workspaceDir, "manifest.json").writeText("""{"name":"$name","main":"index.html"}""")
    }

    private fun webOf(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) webOf(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun js(web: WebView, script: String): String {
        val latch = CountDownLatch(1)
        var out = ""
        instrumentation.runOnMainSync {
            web.evaluateJavascript(script) { value ->
                out = value
                latch.countDown()
            }
        }
        assertTrue("Timed out running JS", latch.await(10, TimeUnit.SECONDS))
        return out
    }

    private fun awaitJs(web: WebView, expr: String, timeoutMs: Long = 15_000): String {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val res = js(web, expr)
            if (res != "null" && res != "false") return res
            SystemClock.sleep(60)
        }
        throw AssertionError("Timed out waiting for JS: $expr")
    }

    private fun unquoteJson(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("\"")) JsonParser.parseString(trimmed).asString else trimmed
    }

    private class LoopbackOpenAiServer : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String get() = "http://127.0.0.1:${server.localPort}/v1"
        private val worker = thread(isDaemon = true, name = "loopback-openai") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: SocketException) { break }
                try {
                    socket.use { s ->
                        val input = BufferedInputStream(s.getInputStream())
                        val headers = StringBuilder()
                        while (true) {
                            val ch = input.read()
                            if (ch < 0) break
                            headers.append(ch.toChar())
                            if (headers.endsWith("\r\n\r\n")) break
                        }
                        val firstLine = headers.lineSequence().firstOrNull().orEmpty()
                        val contentLength = headers.lineSequence()
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                        if (contentLength > 0) {
                            val body = ByteArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val count = input.read(body, read, contentLength - read)
                                if (count < 0) break
                                read += count
                            }
                        }
                        val json = if (firstLine.contains("/models")) {
                            """{"object":"list","data":[{"id":"model-a"},{"id":"model-b"}]}"""
                        } else {
                            """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}"""
                        }
                        val payload = json.toByteArray(Charsets.UTF_8)
                        val response = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: application/json\r\n")
                            append("Content-Length: ${payload.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }.toByteArray(Charsets.UTF_8) + payload
                        s.getOutputStream().write(response)
                        s.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    @Test
    fun subappAiCredentialsSettingsAndRuntimeAreIsolated() {
        val server = LoopbackOpenAiServer()
        try {
            val recordA = newApp("Isolation A")
            val recordB = newApp("Isolation B")
            SubappGrants.setGranted(context, recordB.id, SubappCapability.AI, true)

            val appAiA = manager.forApp(recordA.id)
            val appAiB = manager.forApp(recordB.id)
            val (endpointId, count) = runBlocking {
                appAiA.saveCustomEndpoint(server.baseUrl, "sk-subapp-a-secret", "Server A")
            }
            assertEquals(2, count)
            appAiA.setAllowPaid(true)
            appAiA.setAllowedModels(endpointId, listOf("model-a"))

            assertEquals(listOf(ModelChoice("model-a", "model-a")), runBlocking { appAiA.exposedModels(endpointId) }
                .map { ModelChoice(it.slug, it.displayName) })

            // Subapp B must see nothing from Subapp A.
            assertTrue(appAiB.customEndpoints.isEmpty())
            assertFalse(appAiB.customConnected)
            assertFalse(appAiB.allowPaidModels)
            assertNull(appAiB.allowedModels(endpointId))
            assertFalse(appAiB.registry.exposed().connected)

            val capsA = app.settingsCapabilities(context, recordA)
            val capsB = app.settingsCapabilities(context, recordB)
            assertTrue(capsA.providers.any { it.id == endpointId && it.connected && it.enabled })
            assertTrue(capsB.providers.none { it.connected })

            val intent = Intent(context, SubappRuntimeActivity::class.java)
                .setData(Uri.parse("${BuildConfig.APP_LINK_SCHEME}://subapp/${recordB.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: WebView
                scenario.onActivity { web = webOf(it.findViewById(android.R.id.content))!! }
                awaitJs(web, "document.readyState === 'complete' && !!window.AppSettings")
                js(web, "import(location.origin + '/js/bridge.js').then(m => { window.__b = m; });")
                awaitJs(web, "!!window.__b")

                js(web, "window.__b.hostSettings.status().then(v => { window.__bStatus = JSON.stringify(v); });")
                val statusB = JsonParser.parseString(unquoteJson(awaitJs(web, "window.__bStatus"))).asJsonObject
                val connectedInB = statusB.getAsJsonArray("providers").count { it.asJsonObject.get("connected").asBoolean }
                assertEquals(0, connectedInB)

                js(web, "window.__b.ai.providers().then(v => { window.__bProv = JSON.stringify(v); });")
                val provB = JsonParser.parseString(unquoteJson(awaitJs(web, "window.__bProv"))).asJsonObject
                    .getAsJsonArray("providers")[0].asJsonObject
                assertFalse(provB.get("connected").asBoolean)

                js(web, "window.__b.ai.models('$endpointId').then(() => { window.__bErr = 'unexpected'; }).catch(e => { window.__bErr = e.code || 'err'; });")
                assertEquals("provider", unquoteJson(awaitJs(web, "window.__bErr")))

                js(web, "window.__b.ai.start({providerId:'$endpointId',model:'model-a',instructions:'',input:'hi'}).then(() => { window.__bStart = 'unexpected'; }).catch(e => { window.__bStart = e.code || 'err'; });")
                assertEquals("provider", unquoteJson(awaitJs(web, "window.__bStart")))

                // Wait for appAiB's initial restore to complete so initial connection events cannot race below.
                val restoreDeadline = SystemClock.uptimeMillis() + 5_000
                while (SystemClock.uptimeMillis() < restoreDeadline && (
                    appAiB.openRouterRestoring || appAiB.geminiRestoring || appAiB.claudeRestoring ||
                        appAiB.customRestoring || appAiB.auth.state.value.phase == AuthPhase.RESTORING
                    )
                ) {
                    SystemClock.sleep(50)
                }

                // Mutating Subapp A must NEVER push connection events to Subapp B's WebView.
                js(web, "window.__bConnEvents = []; addEventListener('app2:ai:connection', e => window.__bConnEvents.push(e.detail));")
                instrumentation.runOnMainSync {
                    appAiA.setProviderEnabledForSubapps(endpointId, false)
                    appAiA.setAllowPaid(false)
                    appAiA.setExposure("combined")
                }
                runBlocking { appAiA.removeCustomEndpoint(endpointId) }
                SystemClock.sleep(300)
                assertEquals("0", js(web, "window.__bConnEvents.length"))

                // Mutating Subapp B itself DOES notify Subapp B's WebView.
                instrumentation.runOnMainSync { appAiB.setExposure("openrouter") }
                awaitJs(web, "window.__bConnEvents.some(e => e.providerId === 'openrouter')")
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun cancelProviderOnlyCancelsOwningSubappRequests() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
        val entered = ConcurrentHashMap<String, CountDownLatch>()
        val gates = ConcurrentHashMap<String, CompletableDeferred<String>>()
        entered["a"] = CountDownLatch(1)
        entered["b"] = CountDownLatch(1)
        gates["a"] = CompletableDeferred()
        gates["b"] = CompletableDeferred()

        val fakeRepo = object : InferenceRepository {
            override suspend fun models() = listOf(ModelChoice("fake", "Fake"))
            override suspend fun check(model: String) = "ok"
            override suspend fun generate(model: String, instructions: String, input: String, effort: String?): String {
                entered.getValue(input).countDown()
                return gates.getValue(input).await()
            }
        }
        val registries = ConcurrentHashMap<String, AiProviderRegistry>()
        manager.testRegistryFactory = { id, scope ->
            registries.computeIfAbsent(id) {
                AiProviderRegistry(
                    listOf(AiProvider("chatgpt", "Fake", fakeRepo) { true }),
                    "chatgpt",
                    allowedModels = scope::allowedModels,
                    providerEnabled = scope::isProviderEnabledForSubapps
                )
            }
        }

        val recordA = newApp("Cancel A")
        val recordB = newApp("Cancel B")
        SubappGrants.setGranted(context, recordA.id, SubappCapability.AI, true)
        SubappGrants.setGranted(context, recordB.id, SubappCapability.AI, true)

        lateinit var reqA: String
        lateinit var reqB: String
        instrumentation.runOnMainSync {
            reqA = manager.start(recordA.id, 7101, "chatgpt", "fake", "", "a", null)
            reqB = manager.start(recordB.id, 7102, "chatgpt", "fake", "", "b", null)
        }
        assertTrue(entered.getValue("a").await(15, TimeUnit.SECONDS))
        assertTrue(entered.getValue("b").await(15, TimeUnit.SECONDS))

        instrumentation.runOnMainSync { manager.cancelProvider(recordA.id, "chatgpt") }

        val deadlineA = SystemClock.uptimeMillis() + 10_000
        var resultA = manager.result(reqA)
        while ((resultA == null || !resultA.done) && SystemClock.uptimeMillis() < deadlineA) {
            SystemClock.sleep(50)
            resultA = manager.result(reqA)
        }
        assertNotNull(resultA)
        assertTrue(resultA!!.done)
        assertEquals("authentication", resultA.errorCode)
        assertEquals(false, manager.result(reqB)?.done)

        gates.getValue("b").complete("done:b")
        val deadlineB = SystemClock.uptimeMillis() + 10_000
        var resultB = manager.result(reqB)
        while ((resultB == null || !resultB.done) && SystemClock.uptimeMillis() < deadlineB) {
            SystemClock.sleep(50)
            resultB = manager.result(reqB)
        }
        assertNotNull(resultB)
        assertTrue(resultB!!.done)
        assertEquals("done:b", resultB.text)
    }

    @Test
    fun deletingSubappWipesItsAiSecretsAndPreservesOtherSubapps() {
        val server = LoopbackOpenAiServer()
        try {
            val recordA = newApp("Delete A")
            val recordB = newApp("Keep B")
            val appAiA = manager.forApp(recordA.id)
            val appAiB = manager.forApp(recordB.id)

            val (idA, _) = runBlocking { appAiA.saveCustomEndpoint(server.baseUrl, "sk-key-a", "Endpoint A") }
            val (idB, _) = runBlocking { appAiB.saveCustomEndpoint(server.baseUrl, "sk-key-b", "Endpoint B") }

            val fileA = File(context.noBackupFilesDir, "ai/${recordA.id}/custom-endpoint.enc")
            val fileB = File(context.noBackupFilesDir, "ai/${recordB.id}/custom-endpoint.enc")
            val aliasA = "appapp.ai.${recordA.id}.custom.v1"
            val aliasB = "appapp.ai.${recordB.id}.custom.v1"
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

            assertTrue(fileA.exists())
            assertTrue(fileB.exists())
            assertTrue(keyStore.containsAlias(aliasA))
            assertTrue(keyStore.containsAlias(aliasB))
            assertTrue(context.getSharedPreferences("appapp_ai_${recordA.id}", Context.MODE_PRIVATE).all.isNotEmpty())
            assertTrue(idA.isNotBlank() && idB.isNotBlank())

            assertTrue(repository.delete(recordA.id))

            assertFalse(File(context.noBackupFilesDir, "ai/${recordA.id}").exists())
            assertFalse(fileA.exists())
            keyStore.load(null)
            assertFalse(keyStore.containsAlias(aliasA))
            assertTrue(context.getSharedPreferences("appapp_ai_${recordA.id}", Context.MODE_PRIVATE).all.isEmpty())

            // Subapp B retains its own encrypted key file, KeyStore entry, prefs, and active connection.
            assertTrue(fileB.exists())
            assertTrue(keyStore.containsAlias(aliasB))
            assertTrue(context.getSharedPreferences("appapp_ai_${recordB.id}", Context.MODE_PRIVATE).all.isNotEmpty())
            assertEquals("Endpoint B", manager.forApp(recordB.id).customEndpoint(idB)?.alias)
            assertTrue(manager.forApp(recordB.id).customConnected)
        } finally {
            server.close()
        }
    }

    @Test
    fun libraryPerAppMenuOpensScopedAiSettingsAndPermissionsReflectOwnAi() {
        val server = LoopbackOpenAiServer()
        val beforeOrder = repository.list().map { it.id }
        try {
            val recordA = newApp("Iso Alpha")
            val recordB = newApp("Iso Beta")
            runBlocking { manager.forApp(recordA.id).saveCustomEndpoint(server.baseUrl, "sk-alpha", "Alpha Endpoint") }
            val appAiB = manager.forApp(recordB.id)
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (SystemClock.uptimeMillis() < deadline && (
                appAiB.openRouterRestoring || appAiB.geminiRestoring || appAiB.claudeRestoring ||
                    appAiB.customRestoring || appAiB.auth.state.value.phase == AuthPhase.RESTORING
                )
            ) {
                SystemClock.sleep(50)
            }
            repository.reorder(listOf(recordA.id, recordB.id) + beforeOrder)

            ActivityScenario.launch(SubappLibraryActivity::class.java).use {
                // Global App² Library Settings no longer shows AI services.
                onView(withId(R.id.action_settings)).perform(click())
                onView(withId(R.id.settings_ai_header)).inRoot(isDialog()).check(doesNotExist())
                onView(withId(R.id.settings_btn_close)).inRoot(isDialog()).perform(click())

                // Iso Alpha's library menu -> AI services shows Alpha Endpoint only.
                onView(withContentDescription(context.getString(R.string.library_menu, "Iso Alpha"))).perform(click())
                onView(withText(R.string.library_ai_services)).inRoot(isPlatformPopup()).perform(click())
                onView(withText("Alpha Endpoint")).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withId(R.id.settings_btn_close)).inRoot(isDialog()).perform(click())

                // Iso Beta's library menu -> AI services shows no added services (opens Add AI service picker).
                onView(withContentDescription(context.getString(R.string.library_menu, "Iso Beta"))).perform(click())
                onView(withText(R.string.library_ai_services)).inRoot(isPlatformPopup()).perform(click())
                onView(withText(R.string.ai_choose_service)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                onView(withText("No services added")).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withId(R.id.settings_btn_close)).inRoot(isDialog()).perform(click())

                // Permissions dialog AI summary reflects each subapp's own AI state.
                onView(withContentDescription(context.getString(R.string.library_menu, "Iso Alpha"))).perform(click())
                onView(withText(R.string.library_permissions)).inRoot(isPlatformPopup()).perform(click())
                onView(withText(R.string.library_permission_ai_summary)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())

                onView(withContentDescription(context.getString(R.string.library_menu, "Iso Beta"))).perform(click())
                onView(withText(R.string.library_permissions)).inRoot(isPlatformPopup()).perform(click())
                onView(withText(R.string.library_permission_ai_setup)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
            }
        } finally {
            server.close()
        }
    }
}
