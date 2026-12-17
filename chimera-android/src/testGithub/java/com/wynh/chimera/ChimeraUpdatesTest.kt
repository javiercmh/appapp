package com.wynh.chimera

import com.wynh.appapp.updates.GitHubSource
import com.wynh.appapp.updates.WorkspaceUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
