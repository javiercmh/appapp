package com.wynh.appapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wynh.appapp.bridge.NativeStorageBridge
import com.wynh.appapp.settings.AppSettingsManager
import com.wynh.appapp.updates.GitHubSource
import com.wynh.appapp.updates.SubappUpdateIndicators
import com.wynh.appapp.updates.UpdateDetails
import com.wynh.appapp.updates.UpdatePackage
import com.wynh.appapp.updates.VersionUpdateChecker
import com.wynh.appapp.updates.WorkspaceUpdater
import com.wynh.appapp.workspace.SubappDataBackup
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappRepository
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class IntegratedSettingsAndUpdatesDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val repository by lazy { SubappRepository(context).also { it.ensureMigrated() } }
    private val createdIds = mutableListOf<String>()

    @After
    fun tearDown() {
        createdIds.forEach { runCatching { repository.delete(it) } }
    }

    private fun newStarter(): SubappRecord = repository.createStarter().also { createdIds += it.id }

    private fun webOf(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                webOf(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun js(web: WebView, script: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync {
            web.evaluateJavascript(script) { value ->
                result = value
                latch.countDown()
            }
        }
        assertTrue("Timed out running JS", latch.await(10, TimeUnit.SECONDS))
        return result
    }

    private fun awaitJs(web: WebView, expr: String, timeoutMs: Long = 15_000): String {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val res = js(web, expr)
            if (res != "null" && res != "false") return res
            SystemClock.sleep(80)
        }
        throw AssertionError("Timed out waiting for JS: $expr")
    }

    private fun initBridge(web: WebView) {
        awaitJs(web, "document.readyState === 'complete' && !!window.AppSettings && !!window.AppUpdates")
        js(
            web,
            "import(location.origin + '/js/bridge.js').then(m => { window.__bridge = m; }).catch(e => { window.__bridgeErr = String(e); })"
        )
        assertEquals("true", awaitJs(web, "window.__bridgeErr || !!window.__bridge"))
    }

    private fun unquoteJson(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("\"")) {
            JsonParser.parseString(trimmed).asString
        } else {
            trimmed
        }
    }

    @Test
    fun appSettingsStatusThemeAndFocusedDialogs() {
        val record = newStarter()
        val intent = Intent(context, SubappRuntimeActivity::class.java)
            .setData(Uri.parse("${BuildConfig.APP_LINK_SCHEME}://subapp/${record.id}"))

        ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { web = webOf(it.findViewById(android.R.id.content))!! }
            initBridge(web)

            js(
                web,
                "window.__stayAlive = true; window.__settingsEvents = 0; window.addEventListener('app2:settings', () => { window.__settingsEvents++; });"
            )
            js(
                web,
                "window.__bridge.hostSettings.status().then(v => { window.__statusJson = JSON.stringify(v); })"
            )
            val statusJson = unquoteJson(awaitJs(web, "window.__statusJson"))
            val status = JsonParser.parseString(statusJson).asJsonObject
            assertTrue(status.get("notifications").asBoolean)
            assertTrue(status.get("permissions").asBoolean)
            assertFalse("Starter demo without app2Update should hide JSON backup", status.get("backup").asBoolean)
            val providers = status.getAsJsonArray("providers")
            assertTrue(providers.any { it.asJsonObject.get("id").asString == "chatgpt" })
            assertTrue(providers.any { it.asJsonObject.get("id").asString == "openrouter" })
            assertTrue(providers.any { it.asJsonObject.get("id").asString == "gemini" })
            assertTrue(providers.any { it.asJsonObject.get("id").asString == "claude" })

            // Sync light theme without reloading the WebView page.
            js(web, "window.__bridge.hostSettings.syncTheme('light', false).then(v => { window.__themeRes = String(v); })")
            assertEquals("true", unquoteJson(awaitJs(web, "window.__themeRes")))
            scenario.onActivity { activity ->
                assertEquals(AppCompatDelegate.MODE_NIGHT_NO, activity.delegate.localNightMode)
            }
            assertEquals("true", js(web, "window.__stayAlive === true"))

            // Notifications dialog opens and dispatches app2:settings on close.
            js(web, "window.__bridge.hostSettings.openNotifications({ theme: 'light', followSystem: false })")
            onView(withText(R.string.subapp_notifications_title)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(R.string.library_permissions_done)).inRoot(isDialog()).perform(click())
            awaitJs(web, "window.__settingsEvents >= 1")

            // Permissions dialog opens and dispatches app2:settings on close.
            js(web, "window.__bridge.hostSettings.openPermissions({ theme: 'light', followSystem: false })")
            onView(withText(containsString("Permissions"))).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(R.string.library_permissions_done)).inRoot(isDialog()).perform(click())
            awaitJs(web, "window.__settingsEvents >= 2")

            // OpenRouter provider entry dialog opens over subapp and dispatches app2:settings when cancelled.
            js(web, "window.__bridge.hostSettings.openProvider('openrouter', { theme: 'light', followSystem: false })")
            onView(withText("Add OpenRouter")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
            awaitJs(web, "window.__settingsEvents >= 3")
        }
    }

    @Test
    fun appUpdatesStatusAndOpenReviewWithSeedBackup() {
        val record = newStarter()
        val settings = AppSettingsManager(context)
        val priorAutoCheck = settings.autoCheckUpdates
        val priorHostTime = settings.lastHostAutoCheckAtMillis
        val priorHostTag = settings.dismissedHostUpdateTag
        val priorCachedHost = settings.cachedHostUpdate()
        val source = GitHubSource("test", "app", "main")
        val commit1 = "a".repeat(40)
        val commit2 = "b".repeat(40)
        val manifest1 = """{"name":"Updates Fixture","version":"1.0.0","main":"index.html","app2Update":{"appId":"test.updates","minimumHostVersionCode":1,"github":{"owner":"test","repository":"app","branch":"main"},"managedFiles":["index.html","manifest.json"],"seedFiles":["data/entries.json"]}}"""
        val manifest2 = """{"name":"Updates Fixture","version":"1.1.0","main":"index.html","app2Update":{"appId":"test.updates","minimumHostVersionCode":1,"github":{"owner":"test","repository":"app","branch":"main"},"managedFiles":["index.html","manifest.json"],"seedFiles":["data/entries.json"],"whatsNew":{"1.1.0":["Faster startup"]}}}"""
        val staged = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "upd-fixture-").toFile()
        try {
            File(staged, "manifest.json").writeText(manifest1)
            File(staged, "index.html").writeText("<!doctype html><html><body>v1</body></html>")
            File(staged, "data").mkdirs()
            File(staged, "data/entries.json").writeText("""[{"id":1,"text":"seed"}]""")
            WorkspaceUpdater(record.directory).install(UpdatePackage.parse(manifest1), staged, commit1, 12)

            val pkg2 = UpdatePackage.parse(manifest2)
            val published = VersionUpdateChecker.PublishedVersion(source, commit2, "1.1.0")
            val tree = mapOf("index.html" to "1".repeat(40), "manifest.json" to "2".repeat(40), "data/entries.json" to "3".repeat(40))
            SubappUpdateIndicators.of(context).record(record.id, published, UpdateDetails(source, commit1, commit2, pkg2, null, tree))

            val now = System.currentTimeMillis()
            settings.autoCheckUpdates = true
            settings.lastHostAutoCheckAtMillis = now
            settings.dismissedHostUpdateTag = null
            settings.setLastSubappAutoCheckAtMillis(record.id, now)
            settings.setCachedHostUpdate(
                VersionUpdateChecker.Release(
                    version = "99.0.0",
                    url = "https://github.com/javiercmh/appapp/releases/tag/v99.0.0",
                    tag = "v99.0.0",
                    notes = "Test host release"
                )
            )

            val intent = Intent(context, SubappRuntimeActivity::class.java)
                .setData(Uri.parse("${BuildConfig.APP_LINK_SCHEME}://subapp/${record.id}"))
            ActivityScenario.launch<SubappRuntimeActivity>(intent).use { scenario ->
                lateinit var web: WebView
                scenario.onActivity { web = webOf(it.findViewById(android.R.id.content))!! }
                initBridge(web)

                // Backup capability is true because app2Update declares a .json seedFile.
                js(web, "window.__bridge.hostSettings.status().then(v => { window.__cfg = JSON.stringify(v); })")
                val cfg = JsonParser.parseString(unquoteJson(awaitJs(web, "window.__cfg"))).asJsonObject
                assertTrue(cfg.get("backup").asBoolean)

                // updates.status() reflects subapp + host availability and autoCheck flag.
                js(web, "window.__bridge.updates.status().then(v => { window.__upd = JSON.stringify(v); })")
                val upd = JsonParser.parseString(unquoteJson(awaitJs(web, "window.__upd"))).asJsonObject
                assertTrue(upd.get("supported").asBoolean)
                assertEquals("1.0.0", upd.get("version").asString)
                assertEquals("1.1.0", upd.get("availableVersion").asString)
                assertEquals("99.0.0", upd.get("hostAvailableVersion").asString)
                assertTrue(upd.get("autoCheck").asBoolean)
                assertTrue(upd.get("linked").asBoolean)
                assertEquals("test/app (main)", upd.get("source").asString)

                // Opt-in top banner should be displayed for the cached updates.
                onView(withId(R.id.subapp_update_banner_text)).check(matches(isDisplayed()))

                // Both updates: Review opens the combined sheet; the subapp alone is a secondary link.
                onView(withId(R.id.subapp_update_banner_action)).perform(click())
                onView(withId(R.id.updates_both_action)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withId(R.id.updates_both_app_only)).inRoot(isDialog()).check(matches(isDisplayed()))
                androidx.test.espresso.Espresso.pressBack()
                assertFalse(com.wynh.appapp.updates.UpdateBothSheet.requiresNewerHost(context, record, published))
                // A package asking for a higher host level is locked behind the App² update.
                val locked = UpdatePackage.parse(manifest2.replace("\"minimumHostVersionCode\":1", "\"minimumHostVersionCode\":${com.wynh.appapp.host.HostCompatibility.LEVEL + 1}"))
                SubappUpdateIndicators.of(context).record(record.id, published, UpdateDetails(source, commit1, commit2, locked, null, tree))
                assertTrue(com.wynh.appapp.updates.UpdateBothSheet.requiresNewerHost(context, record, published))
                SubappUpdateIndicators.of(context).record(record.id, published, UpdateDetails(source, commit1, commit2, pkg2, null, tree))

                // updates.open() opens the native check/review flow and emits app2:updates when closed.
                js(
                    web,
                    "window.__updClosed = 0; window.addEventListener('app2:updates', () => { window.__updClosed++; }); window.__bridge.updates.open().then(v => { window.__updOpened = String(v); });"
                )
                assertEquals("true", unquoteJson(awaitJs(web, "window.__updOpened")))
                onView(withId(R.id.update_review_title)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withId(R.id.update_review_cancel)).inRoot(isDialog()).perform(click())
                awaitJs(web, "window.__updClosed >= 1")

                // With commit resolved, UpdateController opens Review with native auto-check switch.
                val commitDownloader = com.wynh.appapp.updates.GitHubUpdateDownloader(context.cacheDir) { url ->
                    object : java.net.HttpURLConnection(url) {
                        override fun connect() {}
                        override fun disconnect() {}
                        override fun usingProxy() = false
                        override fun getResponseCode() = 200
                        override fun getInputStream() = "$commit2\n".byteInputStream()
                    }
                }
                scenario.onActivity { activity ->
                    com.wynh.appapp.updates.UpdateController(activity, record, commitDownloader).open()
                }
                val deadline = SystemClock.uptimeMillis() + 15_000
                var reviewVisible = false
                while (SystemClock.uptimeMillis() < deadline) {
                    instrumentation.waitForIdleSync()
                    val found = instrumentation.uiAutomation.windows.any { w ->
                        w.root?.findAccessibilityNodeInfosByText("Review app update")?.isNotEmpty() == true
                    } || runCatching {
                        onView(withId(R.id.update_review_title)).inRoot(isDialog()).check(matches(withText("Review app update")))
                        true
                    }.getOrDefault(false)
                    if (found) {
                        reviewVisible = true
                        break
                    }
                    SystemClock.sleep(50)
                }
                assertTrue("Timed out waiting for Review app update dialog", reviewVisible)
                onView(withId(R.id.update_review_auto_check)).inRoot(isDialog()).perform(scrollTo())
                onView(withId(R.id.update_review_auto_check)).inRoot(isDialog()).check(matches(isDisplayed())).perform(click())
                assertFalse("Toggling switch inside UpdateController should persist false", settings.autoCheckUpdates)
                onView(withId(R.id.update_review_cancel)).inRoot(isDialog()).perform(click())
            }
        } finally {
            staged.deleteRecursively()
            SubappUpdateIndicators.of(context).clear(record.id)
            settings.clearSubappAutoCheckState(record.id)
            settings.autoCheckUpdates = priorAutoCheck
            settings.lastHostAutoCheckAtMillis = priorHostTime
            settings.dismissedHostUpdateTag = priorHostTag
            settings.setCachedHostUpdate(priorCachedHost)
        }
    }

    @Test
    fun appSettingsManagerAutoUpdatePrefsRoundTrip() {
        val settings = AppSettingsManager(context)
        val priorAuto = settings.autoCheckUpdates
        val priorHostTime = settings.lastHostAutoCheckAtMillis
        val priorHostTag = settings.dismissedHostUpdateTag
        val priorCached = settings.cachedHostUpdate()
        val testId = "test-auto-prefs-id"
        try {
            settings.autoCheckUpdates = true
            assertTrue(settings.autoCheckUpdates)
            settings.lastHostAutoCheckAtMillis = 123456789L
            assertEquals(123456789L, settings.lastHostAutoCheckAtMillis)
            settings.dismissedHostUpdateTag = "v9.9.9"
            assertEquals("v9.9.9", settings.dismissedHostUpdateTag)

            settings.setLastSubappAutoCheckAtMillis(testId, 987654L)
            assertEquals(987654L, settings.lastSubappAutoCheckAtMillis(testId))
            settings.setDismissedSubappUpdateCommit(testId, "abc123")
            assertEquals("abc123", settings.dismissedSubappUpdateCommit(testId))
            settings.clearSubappAutoCheckState(testId)
            assertEquals(0L, settings.lastSubappAutoCheckAtMillis(testId))
            assertNull(settings.dismissedSubappUpdateCommit(testId))

            val release = VersionUpdateChecker.Release(
                version = "2.5.0",
                url = "https://github.com/javiercmh/appapp/releases/tag/v2.5.0",
                devBuild = null,
                tag = "v2.5.0",
                notes = "Auto check notes",
                apk = VersionUpdateChecker.Apk(
                    url = "https://github.com/javiercmh/appapp/releases/download/v2.5.0/app.apk",
                    size = 1024L,
                    sha256 = "f".repeat(64)
                )
            )
            settings.setCachedHostUpdate(release)
            val roundTrip = settings.cachedHostUpdate()
            assertNotNull(roundTrip)
            assertEquals("2.5.0", roundTrip?.version)
            assertEquals("v2.5.0", roundTrip?.tag)
            assertEquals(1024L, roundTrip?.apk?.size)

            settings.setCachedHostUpdate(null)
            assertNull(settings.cachedHostUpdate())
        } finally {
            settings.autoCheckUpdates = priorAuto
            settings.lastHostAutoCheckAtMillis = priorHostTime
            settings.dismissedHostUpdateTag = priorHostTag
            settings.setCachedHostUpdate(priorCached)
            settings.clearSubappAutoCheckState(testId)
        }
    }

    @Test
    fun subappDataBackupRoundTripPreservesCode() {
        val record = newStarter()
        File(record.workspaceDir, "manifest.json").writeText(
            """{"name":"Data Backup App","version":"1.0.0","main":"index.html","app2Update":{"appId":"test.databackup","minimumHostVersionCode":1,"github":{"owner":"test","repository":"backup","branch":"main"},"managedFiles":["index.html","manifest.json"],"seedFiles":["data/entries.json"]}}"""
        )
        File(record.workspaceDir, "data").mkdirs()
        val originalJson = """[{"id":42,"text":"Important user note"}]"""
        File(record.workspaceDir, "data/entries.json").writeText(originalJson)
        File(record.workspaceDir, "index.html").writeText("<!doctype html><html><body>custom code</body></html>")

        val exported = SubappDataBackup.exportBytes(record.workspaceDir)
        val payload = JsonParser.parseString(exported.bytes.toString(Charsets.UTF_8)).asJsonObject
        assertEquals(1, payload.get("format").asInt)
        assertEquals("test.databackup", payload.get("appID").asString)

        File(record.workspaceDir, "data/entries.json").writeText("[]")
        File(record.workspaceDir, "index.html").writeText("<!doctype html><html><body>updated code</body></html>")

        SubappDataBackup.importBytes(record.workspaceDir, exported.bytes)
        assertEquals(originalJson, File(record.workspaceDir, "data/entries.json").readText())
        assertEquals("<!doctype html><html><body>updated code</body></html>", File(record.workspaceDir, "index.html").readText())
    }

    @Test
    fun librarySettingsAutoUpdateSwitchAndNoHostNotificationControls() {
        val settings = AppSettingsManager(context)
        val prior = settings.autoCheckUpdates
        settings.autoCheckUpdates = false
        try {
            ActivityScenario.launch(SubappLibraryActivity::class.java).use {
                onView(withId(R.id.action_settings)).perform(click())
                onView(withId(R.id.settings_ai_header)).inRoot(isDialog()).check(doesNotExist())
                // Notification permissions are asked for inside each subapp, not in App² Settings.
                onView(withText(R.string.settings_group_permissions)).inRoot(isDialog()).check(doesNotExist())

                onView(withId(R.id.settings_switch_auto_updates)).inRoot(isDialog()).perform(scrollTo(), click())
                assertTrue(settings.autoCheckUpdates)
            }
        } finally {
            settings.autoCheckUpdates = prior
        }
    }
}
