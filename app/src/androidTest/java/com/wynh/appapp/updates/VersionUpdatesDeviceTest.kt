package com.wynh.appapp.updates

import android.app.Dialog
import android.content.Intent
import android.os.SystemClock
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import com.google.gson.Gson
import com.wynh.appapp.R
import com.wynh.appapp.SubappLibraryActivity
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.workspace.SubappRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class VersionUpdatesDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val source = GitHubSource("fixture", "updates", "main")
    private val commit = "c".repeat(40)
    private class Response(url: URL, private val body: String) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = body.byteInputStream()
    }
    private fun link(record: SubappRecord, version: String) {
        File(record.workspaceDir, "manifest.json").writeText("""{"name":"Update UX fixture","version":"$version"}""")
        File(record.directory, "update-state.json").writeText(Gson().toJson(InstalledUpdate("test.fixture", version, source, "a".repeat(40), emptyMap(), emptySet())))
    }
    private fun waitUntil(predicate: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 10_000
        while (!predicate()) { check(SystemClock.uptimeMillis() < until) { "Timed out waiting for update UI" }; SystemClock.sleep(30) }
        instrumentation.waitForIdleSync()
    }

    /** The shown and enabled views with [id] in any window, read on the main thread. */
    private fun <T> views(id: Int, read: (List<View>) -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync {
            fun find(view: View): List<View> = (if (view.id == id && view.isShown && view.isEnabled) listOf(view) else emptyList()) +
                ((view as? android.view.ViewGroup)?.let { group -> (0 until group.childCount).flatMap { find(group.getChildAt(it)) } } ?: emptyList())
            result = read(android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap(::find))
        }
        @Suppress("UNCHECKED_CAST") return result as T
    }
    private fun tap(id: Int, index: Int = 0) {
        waitUntil { views(id) { it.size > index } }
        views(id) { it[index].performClick() }
    }

    @Test fun compactSummarySharesRequestsAndKeepsIndicatorsOnFailure() {
        val root = File(context.cacheDir, "version-check-device-test").apply { deleteRecursively(); mkdirs() }
        val records = (1..2).map { index -> SubappRecord("version-fixture-$index", File(root, "$index")).also {
            it.workspaceDir.mkdirs(); link(it, "$index.0")
        } }
        val fail = AtomicBoolean(false)
        val urls = CopyOnWriteArrayList<String>()
        val checker = VersionUpdateChecker { url ->
            urls.add(url.toString())
            if (fail.get()) throw java.net.UnknownHostException("fixture offline")
            Response(url, when {
                url.path.endsWith("/releases/latest") -> """{"draft":false,"prerelease":false,"tag_name":"v999.0"}"""
                url.host == "api.github.com" -> commit
                else -> """{"version":"2.0"}"""
            })
        }
        val scenario = ActivityScenario.launch<SubappLibraryActivity>(Intent(context, SubappLibraryActivity::class.java))
        lateinit var dialog: Dialog
        try {
            scenario.onActivity { activity ->
                dialog = Dialog(activity).apply { setContentView(R.layout.dialog_update_check) }
                val controller = SettingsUpdateController(activity, dialog, { records }, {}, {}, {}, checker = checker)
                dialog.setOnDismissListener { controller.close() }
                dialog.show()
                dialog.findViewById<View>(R.id.settings_check_updates).performClick()
            }
            waitUntil { var enabled = false; scenario.onActivity { enabled = dialog.findViewById<View>(R.id.settings_check_updates).isEnabled }; enabled }
            scenario.onActivity {
                assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.settings_view_release).visibility)
                assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.settings_review_updates).visibility)
                assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.settings_subapp_update_status).visibility)
                assertNotNull(SubappUpdateIndicators.of(context).available(records[0]))
                assertNull(SubappUpdateIndicators.of(context).available(records[1]))
                assertEquals(3, urls.size) // host + one shared commit lookup and manifest
                fail.set(true)
                dialog.findViewById<View>(R.id.settings_check_updates).performClick()
            }
            waitUntil { var enabled = false; scenario.onActivity { enabled = dialog.findViewById<View>(R.id.settings_check_updates).isEnabled }; enabled }
            scenario.onActivity {
                assertEquals(View.GONE, dialog.findViewById<View>(R.id.settings_view_release).visibility)
                assertTrue(dialog.findViewById<View>(R.id.settings_check_updates).isEnabled)
                assertNotNull(SubappUpdateIndicators.of(context).available(records[0]))
                dialog.dismiss()
            }
        } finally {
            scenario.close()
            records.forEach { SubappUpdateIndicators.of(context).clear(it.id) }
            root.deleteRecursively()
        }
    }

    @Test fun badgeSurvivesRecreationAndHighlightsOnlyTheMarkedAppsMenu() {
        val repository = SubappRepository(context)
        repository.ensureMigrated()
        val original = repository.list().map { it.id }
        val records = (1..2).map { repository.createStarter().also { record -> link(record, "1.0") } }
        repository.reorder(records.map { it.id } + original)
        val store = SubappUpdateIndicators.of(context)
        store.record(records[0].id, VersionUpdateChecker.PublishedVersion(source, commit, "2.0"))
        val scenario = ActivityScenario.launch<SubappLibraryActivity>(Intent(context, SubappLibraryActivity::class.java))
        try {
            fun assertBadgesAndOpen() {
                waitUntil { var ready = false; scenario.onActivity { ready = it.findViewById<RecyclerView>(R.id.app_list).findViewHolderForAdapterPosition(2) != null }; ready }
                scenario.onActivity { activity ->
                    val list = activity.findViewById<RecyclerView>(R.id.app_list)
                    val marked = list.findViewHolderForAdapterPosition(1)!!.itemView
                    val plain = list.findViewHolderForAdapterPosition(2)!!.itemView
                    assertEquals(View.VISIBLE, marked.findViewById<View>(R.id.app_update).visibility)
                    assertEquals(View.GONE, plain.findViewById<View>(R.id.app_update).visibility)
                    assertNotEquals(plain.findViewById<View>(R.id.app_menu).contentDescription, marked.findViewById<View>(R.id.app_menu).contentDescription)
                    marked.findViewById<View>(R.id.app_menu).performClick()
                }
                onView(withId(R.id.update_menu_label)).check(matches(isDisplayed()))
                onView(withId(R.id.update_menu_label)).check { view, error ->
                    if (error != null) throw error
                    assertTrue((view as android.widget.TextView).typeface.isBold)
                }
                pressBack()
            }
            assertBadgesAndOpen()
            scenario.recreate()
            assertBadgesAndOpen()
        } finally {
            scenario.close()
            records.forEach { store.clear(it.id); repository.delete(it.id) }
            repository.reorder(original)
        }
    }
    private fun manifest(version: String, whatsNew: String? = null) = """{"name":"Review fixture","version":"$version","app2Update":{"appId":"test.review","minimumHostVersionCode":1,"github":{"owner":"fixture","repository":"updates","branch":"main"},"managedFiles":["index.html","manifest.json"],"seedFiles":[]${if (whatsNew != null) ""","whatsNew":$whatsNew""" else ""}}}"""
    private val compare = """{"status":"ahead","ahead_by":1,"behind_by":0,"total_commits":1,"commits":[{"commit":{"message":"Fixture commit"}}],
        "files":[{"filename":"index.html","status":"modified"},{"filename":"manifest.json","status":"modified"}]}"""

    /** [count] apps at 1.0 whose check found 2.0, with everything the review needs already stored. */
    private fun withUpdates(count: Int, test: (List<SubappRecord>, GitHubUpdateDownloader, MutableList<String>, ActivityScenario<SubappLibraryActivity>) -> Unit) {
        val root = File(context.cacheDir, "review-device-test").apply { deleteRecursively(); mkdirs() }
        val initial = File(root, "initial").apply { mkdirs() }
        File(initial, "manifest.json").writeText(manifest("1.0"))
        File(initial, "index.html").writeText("old code")
        val indicators = SubappUpdateIndicators.of(context)
        val records = (1..count).map { index -> SubappRecord("review-fixture-$index", File(root, "$index")).also { record ->
            record.workspaceDir.mkdirs()
            File(record.workspaceDir, "index.html").writeText("fixture")
            WorkspaceUpdater(record.directory).install(UpdatePackage.parse(manifest("1.0")), initial, "a".repeat(40), 100)
            File(record.workspaceDir, "data").mkdirs()
            File(record.workspaceDir, "data/records.json").writeText("personal fixture records")
            indicators.record(record.id, VersionUpdateChecker.PublishedVersion(source, commit, "2.0"),
                UpdateDetails(source, "a".repeat(40), commit, UpdatePackage.parse(manifest("2.0")), Comparison.parse(compare)))
        } }
        val requests = CopyOnWriteArrayList<String>()
        val downloader = GitHubUpdateDownloader(context.cacheDir) { url ->
            requests.add(url.path)
            Response(url, if (url.path.endsWith("manifest.json")) manifest("2.0") else "new code")
        }
        val scenario = ActivityScenario.launch<SubappLibraryActivity>(Intent(context, SubappLibraryActivity::class.java))
        try {
            test(records, downloader, requests, scenario)
            records.forEach { assertEquals("personal fixture records", File(it.workspaceDir, "data/records.json").readText()) }
        } finally {
            scenario.close()
            records.forEach { indicators.clear(it.id) }
            root.deleteRecursively()
        }
    }
    private fun version(record: SubappRecord) = WorkspaceUpdater(record.directory).currentVersion()

    @Test fun singleUpdateOpensWithoutNetworkAndClosingItChangesNothing() = withUpdates(1) { records, downloader, requests, scenario ->
        val record = records.single()
        lateinit var activity: SubappLibraryActivity
        scenario.onActivity { activity = it; it.reviewUpdates(records, downloader) }
        waitUntil { views(R.id.subapp_update_action) { it.isNotEmpty() } }
        assertEquals("the check already read what the sheet shows", emptyList<String>(), requests)
        pressBack()
        waitUntil { views(R.id.subapp_update_action) { it.isEmpty() } }
        assertEquals("1.0", version(record))
        assertNotNull(SubappUpdateIndicators.of(context).available(record))

        scenario.onActivity { it.reviewUpdates(records, downloader) }
        tap(R.id.subapp_update_action)
        waitUntil { version(record) == "2.0" && !activity.isUpdating(record.id) }
        assertEquals("new code", File(record.workspaceDir, "index.html").readText())
        assertNull(SubappUpdateIndicators.of(context).available(record))
    }

    @Test fun preloadedUpdateInstallsWithoutAnyNetwork() = withUpdates(1) { records, downloader, requests, scenario ->
        val record = records.single()
        val store = SubappUpdateIndicators.of(context)
        val preloads = UpdatePreloads.of(context)
        // A truncated comparison, as GitHub sends for a large update, with the file tree that replaces it.
        val files = (1..Comparison.MAX_FILES).map { ChangedFile("docs/$it.md", "modified") }
        val details = UpdateDetails(source, "a".repeat(40), commit, UpdatePackage.parse(manifest("2.0")),
            Comparison("ahead", 1, 0, 1, listOf("Fixture commit"), files), mapOf("index.html" to "1".repeat(40), "manifest.json" to "2".repeat(40)))
        store.record(record.id, store.available(record)!!, details)
        try {
            preloads.load(record, details, downloader)
            assertNotNull(preloads.find(record.id, commit))
            assertEquals("preloading installs nothing", "1.0", version(record))
            requests.clear()
            scenario.onActivity { it.reviewUpdates(records, downloader) }
            tap(R.id.subapp_update_action)
            waitUntil { version(record) == "2.0" }
            assertEquals(emptyList<String>(), requests)
            assertEquals("new code", File(record.workspaceDir, "index.html").readText())
            waitUntil { preloads.find(record.id, commit) == null }
        } finally { preloads.clear(record.id) }
    }

    @Test fun updateAllLeavesAnUpdateWithWarningsForItsOwnReview() = withUpdates(3) { records, downloader, _, scenario ->
        File(records[2].workspaceDir, "index.html").writeText("edited by the user")
        scenario.onActivity { it.reviewUpdates(records, downloader) }
        tap(R.id.updates_all)
        waitUntil { version(records[0]) == "2.0" && version(records[1]) == "2.0" }
        waitUntil { views(R.id.update_action) { it.size == 1 } }
        assertEquals("edited by the user", File(records[2].workspaceDir, "index.html").readText())
        assertNotNull(SubappUpdateIndicators.of(context).available(records[2]))

        tap(R.id.update_action)
        waitUntil { views(R.id.subapp_update_warning_card) { it.isNotEmpty() } }
        assertEquals("1.0", version(records[2]))
        tap(R.id.subapp_update_action)
        waitUntil { version(records[2]) == "2.0" }
        assertEquals("new code", File(records[2].workspaceDir, "index.html").readText())
    }

    @Test fun appTwoCarriesTheTickedAppsIncludingOneThatNeedsIt() = withUpdates(3) { records, _, _, scenario ->
        val store = SubappUpdateIndicators.of(context)
        val tooNew = UpdatePackage.parse(manifest("2.0").replace("\"minimumHostVersionCode\":1", "\"minimumHostVersionCode\":${com.wynh.appapp.host.HostCompatibility.LEVEL + 1}"))
        store.record(records[1].id, store.available(records[1])!!, UpdateDetails(source, "a".repeat(40), commit, tooNew, Comparison.parse(compare)))
        File(records[2].workspaceDir, "index.html").writeText("edited by the user")
        val chained = ChainedUpdate.of(context).apply { clear() }
        val prefs = context.getSharedPreferences("chained_update", android.content.Context.MODE_PRIVATE)
        fun saved() = prefs.getString("apps", null)?.split("\n")?.toSet().orEmpty()
        val release = VersionUpdateChecker.Release("99.0.0", "https://github.com/javiercmh/appapp/releases", apk = VersionUpdateChecker.Apk("https://invalid.invalid/a.apk", 1_000_000, "a".repeat(64)))
        fun boxes() = views(R.id.update_check) { list -> list.map { val box = it as android.widget.CompoundButton; box.isChecked to box.isEnabled } }
        fun allBoxes(): List<Pair<Boolean, Boolean>> {
            var result = emptyList<Pair<Boolean, Boolean>>()
            instrumentation.runOnMainSync {
                fun find(view: View): List<View> = (if (view.id == R.id.update_check) listOf(view) else emptyList()) +
                    if (view is android.view.ViewGroup) (0 until view.childCount).flatMap { find(view.getChildAt(it)) } else emptyList()
                result = android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap(::find)
                    .map { val box = it as android.widget.CompoundButton; box.isChecked to box.isEnabled }
            }
            return result
        }
        try {
            for (dismiss in listOf(R.id.updates_cancel, R.id.updates_later)) {
                scenario.onActivity { it.reviewHostUpdate(release, records = { records }) }
                waitUntil { views(R.id.updates_all) { it.size == 1 } && boxes().size >= 3 }
                // App², the plain update and the one that needs the new App² are ticked; the edited one is not.
                assertEquals(listOf(true, true, true, false), allBoxes().map { it.first })
                tap(R.id.updates_all)
                waitUntil { saved() == setOf(records[0].id, records[1].id) }
                // The download fails (no such address), which leaves the sheet open to decline.
                waitUntil { views(R.id.updates_error) { it.isNotEmpty() } }
                if (dismiss == R.id.updates_later) tap(R.id.updates_later) else pressBack()
                waitUntil { views(R.id.updates_all) { it.isEmpty() } && saved().isEmpty() }
            }
            scenario.onActivity { it.reviewHostUpdate(release, records = { records }) }
            waitUntil { views(R.id.updates_all) { it.size == 1 } }
            tap(R.id.update_check, 0)
            waitUntil { allBoxes()[2].second.not() }
            assertEquals("1.0", version(records[0]))
        } finally { chained.clear() }
    }

    @Test fun waitingUpdatesSurviveRecreationAndAFailureDoesNotStopTheRest() = withUpdates(2) { records, _, _, scenario ->
        val calls = AtomicBoolean(false)
        val release = java.util.concurrent.CountDownLatch(1)
        val downloader = GitHubUpdateDownloader(context.cacheDir) { url ->
            if (calls.compareAndSet(false, true)) { release.await(); throw java.net.UnknownHostException("fixture offline") }
            Response(url, if (url.path.endsWith("manifest.json")) manifest("2.0") else "new code")
        }
        scenario.onActivity { it.reviewUpdates(records, downloader) }
        tap(R.id.updates_all)
        waitUntil { calls.get() }
        scenario.recreate()
        release.countDown()
        waitUntil { version(records[1]) == "2.0" }
        assertEquals("1.0", version(records[0]))
        assertNotNull(SubappUpdateIndicators.of(context).available(records[0]))
    }

    /** Text of the shown [id] views, in window order. */
    private fun texts(id: Int) = views(id) { list -> list.map { (it as android.widget.TextView).text.toString() } }

    @Test fun reviewShowsThePublishersReleaseNotesInsteadOfCommits() = withUpdates(2) { records, downloader, _, scenario ->
        // LingoMage-like notes: the full history, newest first, including the installed version.
        val notes = """{"2.0":["Use the app in English, German, …","Choose a regional variety for each language you learn"],
            "1.5":["Stories load faster"],"1.0":["Already installed"]}"""
        val store = SubappUpdateIndicators.of(context)
        records.forEach { record ->
            store.record(record.id, store.available(record)!!,
                UpdateDetails(source, "a".repeat(40), commit, UpdatePackage.parse(manifest("2.0", notes)), Comparison.parse(compare)))
        }
        scenario.onActivity { it.reviewUpdates(records.take(1), downloader) }
        waitUntil { texts(R.id.subapp_update_notes).any { "regional variety" in it } }
        val short = texts(R.id.subapp_update_notes).single()
        assertTrue(short.startsWith("2.0\nUse the app in English"))
        assertFalse("the rest waits behind Show more", "Stories load faster" in short)
        tap(R.id.subapp_update_more)
        waitUntil { texts(R.id.subapp_update_notes).single().contains("Stories load faster") }
        val all = texts(R.id.subapp_update_notes).single()
        assertTrue("an earlier skipped version follows under its number", all.contains("1.5\nStories load faster"))
        assertFalse("the installed version's notes are not new", "Already installed" in all)
        assertFalse("notes replace commit subjects", "Fixture commit" in all)
        pressBack()
        waitUntil { views(R.id.subapp_update_action) { it.isEmpty() } }

        scenario.onActivity { it.reviewUpdates(records, downloader) }
        waitUntil { views(R.id.updates_notes_toggle) { it.size == 1 } && views(R.id.updates_all) { it.size == 1 } }
        tap(R.id.updates_notes_toggle)
        waitUntil { texts(R.id.updates_notes).isNotEmpty() }
        val row = texts(R.id.updates_notes).single()
        assertTrue(row.contains("regional variety") && row.contains("1.5") && "Fixture commit" !in row)
        assertEquals("reviewing installs nothing", listOf("1.0", "1.0"), records.map(::version))
    }
}
