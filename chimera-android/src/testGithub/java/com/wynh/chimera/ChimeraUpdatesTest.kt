package com.wynh.chimera

import com.wynh.appapp.updates.GitHubSource
import com.wynh.appapp.updates.WorkspaceUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class ChimeraUpdatesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val source = GitHubSource("owner", "repo", "main")
    private val digest = "sha256:" + "a".repeat(64)

    private fun release(tag: String, pre: Boolean, asset: String = "App-$tag.apk", draft: Boolean = false) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"body":"notes","assets":[{"name":"$asset","size":1000,"digest":"$digest"}]}"""

    private fun feed(vararg items: String) = items.joinToString(",", "[", "]")

    @Test
    fun devInstallFollowsNewestDevBuildOnly() {
        val text = feed(release("v9.0.0", false), release("chimera-dev-3", true), release("chimera-dev-5", true), release("chimera-dev-2", true))
        val found = ChimeraUpdates.parseApp(text, source, dev = true, installedCode = 3, installedName = "1.0-dev.3")
        assertEquals("chimera-dev-5", found?.tag)
        assertEquals(5L, found?.devBuild)
        assertEquals("https://github.com/owner/repo/releases/download/chimera-dev-5/App-chimera-dev-5.apk", found?.apk?.url)
        assertNull(ChimeraUpdates.parseApp(text, source, dev = true, installedCode = 5, installedName = "x"))
    }

    @Test
    fun stableInstallFollowsNewestStableVersionAndIgnoresDevAndDrafts() {
        val text = feed(release("v1.8.1", false), release("v1.9.0", false), release("v2.0.0", false, draft = true), release("chimera-dev-9", true))
        assertEquals("1.9.0", ChimeraUpdates.parseApp(text, source, dev = false, installedCode = 1, installedName = "1.8.1")?.version)
        assertNull(ChimeraUpdates.parseApp(text, source, dev = false, installedCode = 1, installedName = "1.9.0"))
    }

    @Test
    fun releaseWithoutAVerifiableApkIsSkipped() {
        val broken = """{"tag_name":"v3.0.0","draft":false,"prerelease":false,"assets":[{"name":"a.apk","size":1,"digest":"md5:1"}]}"""
        assertNull(ChimeraUpdates.parseApp(feed(broken), source, dev = false, installedCode = 1, installedName = "1.0.0"))
    }

    @Test
    fun selectsGitHubApkWhenStoreArtifactsAreAlsoAttached() {
        val offered = """{"tag_name":"v3.0.0","draft":false,"prerelease":false,"assets":[
            {"name":"demo-github.apk","size":1000,"digest":"$digest"},
            {"name":"demo-store.apk","size":1000,"digest":"$digest"},
            {"name":"demo-store.aab","size":1000,"digest":"$digest"}
        ]}"""
        val result = ChimeraUpdates.parseApp(feed(offered), source, dev = false, installedCode = 1, installedName = "1.0.0")
        assertEquals("https://github.com/owner/repo/releases/download/v3.0.0/demo-github.apk", result?.apk?.url)
    }

    @Test
    fun bundledPlaceholderSourceIsNotLinked() {
        assertEquals(true, ChimeraUpdates.isUnlinkedSource(GitHubSource("chimera", "bundled", "main")))
        assertEquals(false, ChimeraUpdates.isUnlinkedSource(source))
    }

    @Test
    fun samePublisherAndRepositoryIsNotAChange() {
        assertNull(ChimeraUpdates.publisherChange("com.a.b", source, "com.a.b", GitHubSource("Owner", "Repo", "main")))
    }

    @Test
    fun changedRepositoryOrAppIdIsReportedWithBothSides() {
        val moved = GitHubSource("other", "repo", "main")
        val repo = ChimeraUpdates.publisherChange("com.a.b", source, "com.a.b", moved)
        assertEquals(ChimeraUpdates.PublisherChange("com.a.b", "com.a.b", source, moved), repo)
        // Only the publisher ID changes: the followed repository stays.
        val id = ChimeraUpdates.publisherChange("com.a.b", source, "com.a.c", source)
        assertEquals(ChimeraUpdates.PublisherChange("com.a.b", "com.a.c", source, source), id)
    }

    private fun manifest(version: String) =
        """{"name":"Test App","version":"$version","app2Update":{"appId":"com.example.test","minimumHostVersionCode":11,"github":{"owner":"chimera","repository":"bundled","branch":"main"},"managedFiles":["index.html","manifest.json"],"seedFiles":[]}}"""

    private fun config(version: String, commit: String, files: Set<String>) = ChimeraConfig(
        appId = "com.example.test", subappUuid = "11111111-2222-5333-8444-555555555555", name = "Test App", version = version, commit = commit,
        minimumHostLevel = 11, aiProviders = listOf("custom"), orientation = "any", settingsEntry = "integrated", files = files.sorted(),
    )

    private fun launch(root: File, stage: File, version: String, commit: String, html: String) {
        val assets = mapOf("index.html" to html, "manifest.json" to manifest(version))
        ChimeraBundleInstaller.ensureInstalled(root, stage, config(version, commit, assets.keys),
            { ByteArrayInputStream(assets.getValue(it).toByteArray()) })
    }

    @Test
    fun newerBundleReplacesContentButAnOlderBundleNeverTurnsLiveContentBack() {
        val root = temp.newFolder("subapps"); val stage = temp.newFolder("stage")
        val dir = File(root, "11111111-2222-5333-8444-555555555555/workspace")
        launch(root, stage, "1.0.0", "1".repeat(40), "bundle 1.0.0")
        // The user updated the content in place to 1.2.0.
        val updater = WorkspaceUpdater(dir.parentFile)
        File(dir, "index.html").writeText("live 1.2.0")
        updater.install(
            com.wynh.appapp.updates.UpdatePackage.parse(manifest("1.2.0")),
            temp.newFolder("files").also { File(it, "index.html").writeText("live 1.2.0"); File(it, "manifest.json").writeText(manifest("1.2.0")) },
            "3".repeat(40), 11, acceptMismatch = true)
        // An APK with an older bundle (1.1.0) is installed: live content stays.
        launch(root, stage, "1.1.0", "2".repeat(40), "bundle 1.1.0")
        assertEquals("live 1.2.0", File(dir, "index.html").readText())
        // A later APK with a newer bundle (1.3.0) does replace it.
        launch(root, stage, "1.3.0", "4".repeat(40), "bundle 1.3.0")
        assertEquals("bundle 1.3.0", File(dir, "index.html").readText())
    }

    // A review reads only the file listing; the content is downloaded by the install, without files already present.

    private val newCommit = "d".repeat(40)

    private fun contentManifest(version: String) =
        """{"name":"Test App","version":"$version","app2Update":{"appId":"com.example.test","minimumHostVersionCode":1,"github":{"owner":"owner","repository":"repo","branch":"main"},"managedFiles":["index.html","manifest.json","same.js"],"seedFiles":[]}}"""

    private fun tree(vararg files: Pair<String, String>): String = files.joinToString(",", """{"truncated":false,"tree":[""", "]}") { (path, content) ->
        val file = temp.newFile().also { it.writeText(content) }
        """{"path":"$path","type":"blob","mode":"100644","sha":"${com.wynh.appapp.updates.gitBlobId(file)}"}"""
    }

    private class Response(url: java.net.URL, val body: ByteArray?) : java.net.HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = if (body == null) 403 else 200
        override fun getInputStream() = body!!.inputStream()
    }

    private class Fixture(val updates: ChimeraUpdates, val requests: MutableList<String>, val workspace: File, val cache: File)

    private fun fixture(listing: Boolean = true): Fixture {
        val files = temp.newFolder("files"); val cache = temp.newFolder("cache")
        val record = com.wynh.appapp.workspace.SubappRecord("app1", File(files, "subapps/app1"))
        File(record.workspaceDir, "index.html").also { it.parentFile.mkdirs() }.writeText("old")
        File(record.workspaceDir, "same.js").writeText("same")
        File(record.workspaceDir, "manifest.json").writeText(contentManifest("1.0.0"))
        val staging = temp.newFolder("staging-source").also {
            File(it, "index.html").writeText("old"); File(it, "same.js").writeText("same"); File(it, "manifest.json").writeText(contentManifest("1.0.0"))
        }
        WorkspaceUpdater(record.directory).install(
            com.wynh.appapp.updates.UpdatePackage.parse(contentManifest("1.0.0")), staging, "1".repeat(40), 1, acceptMismatch = true)
        val requests = mutableListOf<String>()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir() = files
            override fun getCacheDir() = cache
            override fun getPackageName() = "com.example.test"
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = MemoryPrefs
        }
        val updates = ChimeraUpdates(context, record) { url ->
            synchronized(requests) { requests.add(url.toString()) }
            Response(url, when {
                "/git/trees/" in url.path -> if (!listing) null else
                    tree("index.html" to "new", "same.js" to "same", "manifest.json" to contentManifest("1.1.0")).toByteArray()
                url.path.endsWith("manifest.json") -> contentManifest("1.1.0").toByteArray()
                url.path.endsWith("same.js") -> "same".toByteArray()
                else -> "new".toByteArray()
            })
        }
        return Fixture(updates, requests, record.workspaceDir, File(cache, "chimera-update"))
    }

    private val update get() = ChimeraUpdates.ContentUpdate(source, newCommit, com.wynh.appapp.updates.UpdatePackage.parse(contentManifest("1.1.0")))

    private fun leftovers(cache: File) = cache.listFiles()?.size ?: 0

    private fun Fixture.downloads() = requests.filter { "raw.githubusercontent.com" in it }.map { it.substringAfterLast('/') }.sorted()

    @Test
    fun aReviewDownloadsNothingAndTheInstallOnlyWhatChanged() {
        val f = fixture()
        val review = f.updates.reviewContent(update)
        assertEquals(1, f.requests.size)
        assertEquals(emptyList<String>(), f.downloads())
        assertEquals(0, leftovers(f.cache))
        assertEquals(listOf("index.html", "manifest.json"), review.preview!!.changed.sorted())
        assertEquals("old", File(f.workspace, "index.html").readText())
        f.updates.applyContent(review)
        assertEquals(listOf("index.html", "manifest.json"), f.downloads())
        assertEquals("new", File(f.workspace, "index.html").readText())
        assertEquals("same", File(f.workspace, "same.js").readText())
        assertEquals(0, leftovers(f.cache))
    }

    @Test
    fun withoutAFileListingTheReviewStillDownloadsNothing() {
        val f = fixture(listing = false)
        File(f.workspace, "same.js").writeText("edited")
        val review = f.updates.reviewContent(update)
        assertNull(review.preview)
        assertEquals(listOf("same.js"), review.edited)
        assertEquals(emptyList<String>(), f.downloads())
        f.updates.applyContent(review)
        assertEquals(listOf("index.html", "manifest.json", "same.js"), f.downloads())
        assertEquals("new", File(f.workspace, "index.html").readText())
        assertEquals("same", File(f.workspace, "same.js").readText())
    }

    @Test
    fun aFileEditedAfterTheReviewIsDownloadedInsteadOfReused() {
        val f = fixture()
        val review = f.updates.reviewContent(update)
        File(f.workspace, "same.js").writeText("edited")
        f.updates.applyContent(review)
        assertEquals("same", File(f.workspace, "same.js").readText())
    }

    @Test
    fun aReviewOfAnotherInstalledCommitIsRefused() {
        val f = fixture()
        val review = f.updates.reviewContent(update)
        f.updates.applyContent(review)
        assertTrue(runCatching { f.updates.applyContent(review) }.isFailure)
        assertEquals("new", File(f.workspace, "index.html").readText())
        assertEquals(0, leftovers(f.cache))
    }

    @Test
    fun anInstallClearsCrashLeftovers() {
        val f = fixture()
        File(f.cache, "update-crashed").also { it.mkdirs(); File(it, "x").writeText("x") }
        f.updates.applyContent(f.updates.reviewContent(update))
        assertEquals(0, leftovers(f.cache))
    }

    @Test
    fun aFailedHalfOfACheckKeepsWhatWasFoundAndStaysDue() {
        ChimeraUpdates.record(MemoryPrefs, 100, 7, Result.success("1.1.0"), Result.success("2.0.0"))
        assertEquals(100L, MemoryPrefs.getLong("last_checked", 0))
        ChimeraUpdates.record(MemoryPrefs, 200, 7, Result.failure(IllegalStateException("403")), Result.success(null))
        assertEquals("1.1.0", MemoryPrefs.getString("found_content", null))
        assertEquals(null, MemoryPrefs.getString("found_app", null))
        assertEquals(100L, MemoryPrefs.getLong("last_checked", 0))
        assertEquals(7L, MemoryPrefs.getLong("checked_build", 0))
    }

    @Test
    fun findingsOfAnEarlierApkAreNotReported() {
        MemoryPrefs.edit().clear().apply()
        ChimeraUpdates.record(MemoryPrefs, 100, 7, Result.success("1.1.0"), Result.success("2.0.0"))
        assertEquals("1.1.0" to "2.0.0", ChimeraUpdates.cached(MemoryPrefs, 7))
        assertEquals(null to null, ChimeraUpdates.cached(MemoryPrefs, 8))
        // A check on the new APK that fails for the app must not bring the old finding back.
        ChimeraUpdates.record(MemoryPrefs, 200, 8, Result.success(null), Result.failure(IllegalStateException("offline")))
        assertEquals(null to null, ChimeraUpdates.cached(MemoryPrefs, 8))
    }

    @Test
    fun checkFailuresCarryTheCodesAPageCanWord() {
        fun code(e: Exception) = ChimeraUpdateBridge.checkFailureCode(e)
        assertEquals("rate_limited", code(IllegalStateException("GitHub request failed (403): API rate limit exceeded")))
        assertEquals("repository_not_found", code(IllegalStateException("GitHub request failed (404)")))
        assertEquals("offline", code(java.net.UnknownHostException("api.github.com")))
        assertEquals("failed", code(IllegalStateException("anything else")))
    }

    private object MemoryPrefs : android.content.SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll() = values.toMap()
        override fun getString(key: String?, defValue: String?) = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = values[key] as? Boolean ?: defValue
        override fun contains(key: String?) = key in values
        override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
            override fun putString(k: String?, v: String?) = apply { values[k!!] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = this
            override fun putInt(k: String?, v: Int) = apply { values[k!!] = v }
            override fun putLong(k: String?, v: Long) = apply { values[k!!] = v }
            override fun putFloat(k: String?, v: Float) = apply { values[k!!] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { values[k!!] = v }
            override fun remove(k: String?) = apply { values.remove(k) }
            override fun clear() = apply { values.clear() }
            override fun commit() = true
            override fun apply() {}
        }
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
