package com.wynh.chimera

import com.wynh.appapp.updates.WorkspaceUpdater
import com.wynh.appapp.workspace.LibraryIndex
import com.wynh.appapp.workspace.LibraryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class ChimeraBundleInstallerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val commit1 = "1".repeat(40)
    private val commit2 = "2".repeat(40)
    private val uuid = "11111111-2222-5333-8444-555555555555"

    private fun manifest(
        version: String,
        managed: List<String>,
        seeds: List<String>
    ): String {
        val managedJson = managed.joinToString(",") { "\"$it\"" }
        val seedsJson = seeds.joinToString(",") { "\"$it\"" }
        return """{"name":"Test App","version":"$version","app2Update":{"appId":"com.example.test","minimumHostVersionCode":11,"github":{"owner":"chimera","repository":"bundled","branch":"main"},"managedFiles":[$managedJson],"seedFiles":[$seedsJson]}}"""
    }

    @Test
    fun firstLaunchInstallsManagedAndSeedFilesAndRepeatLaunchIsNoOp() {
        val subappsRoot = temp.newFolder("subapps")
        val stageDir = temp.newFolder("stage")
        val assets = mapOf(
            "index.html" to "<h1>v1</h1>",
            "js/old.js" to "console.log('old');",
            "data/entries.json" to "[]",
            "manifest.json" to manifest("1.0.0", listOf("index.html", "manifest.json", "js/old.js"), listOf("data/entries.json"))
        )
        val config = ChimeraConfig(
            appId = "com.example.test",
            subappUuid = uuid,
            name = "Test App",
            version = "1.0.0",
            commit = commit1,
            minimumHostLevel = 11,

            aiProviders = listOf("chatgpt", "openrouter"),
            orientation = "any",
            settingsEntry = "integrated",
            files = assets.keys.sorted()
        )
        var firstInstallCount = 0

        val record = ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = config,
            openAsset = { path -> ByteArrayInputStream(assets.getValue(path).toByteArray()) },
            onFirstInstall = { _, _ -> firstInstallCount++ }
        )

        assertEquals(1, firstInstallCount)
        assertEquals("<h1>v1</h1>", File(record.workspaceDir, "index.html").readText())
        assertEquals("[]", File(record.workspaceDir, "data/entries.json").readText())
        assertNotNull(WorkspaceUpdater(record.directory).installed())
        assertTrue(File(subappsRoot, "index.json").readText().contains(uuid))
        assertEquals(uuid, File(subappsRoot, "migration_complete").readText())

        // Simulate user edits to both a seed file and a custom user data file.
        File(record.workspaceDir, "data/entries.json").writeText("""[{"note":"saved"}]""")
        File(record.workspaceDir, "data/custom.json").writeText("""{"kept":true}""")

        // Repeat launch with matching version and commit must not overwrite user data or invoke first-install hook.
        ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = config,
            openAsset = { path -> ByteArrayInputStream(assets.getValue(path).toByteArray()) },
            onFirstInstall = { _, _ -> firstInstallCount++ }
        )
        assertEquals(1, firstInstallCount)
        assertEquals("""[{"note":"saved"}]""", File(record.workspaceDir, "data/entries.json").readText())
    }

    @Test
    fun updateReplacesManagedFilesRemovesObsoleteCodeAndPreservesUserData() {
        val subappsRoot = temp.newFolder("subapps")
        val stageDir = temp.newFolder("stage")
        val v1Assets = mapOf(
            "index.html" to "<h1>v1</h1>",
            "js/old.js" to "old",
            "data/entries.json" to "[]",
            "manifest.json" to manifest("1.0.0", listOf("index.html", "manifest.json", "js/old.js"), listOf("data/entries.json"))
        )
        val v1Config = ChimeraConfig(
            appId = "com.example.test",
            subappUuid = uuid,
            name = "Test App",
            version = "1.0.0",
            commit = commit1,
            minimumHostLevel = 11,

            aiProviders = listOf("openrouter"),
            orientation = "any",
            settingsEntry = "integrated",
            files = v1Assets.keys.sorted()
        )
        val record = ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = v1Config,
            openAsset = { path -> ByteArrayInputStream(v1Assets.getValue(path).toByteArray()) },
        )

        File(record.workspaceDir, "data/entries.json").writeText("""[{"note":"user story"}]""")
        File(record.workspaceDir, "data/custom.json").writeText("""{"custom":1}""")

        val v2Assets = mapOf(
            "index.html" to "<h1>v2</h1>",
            "js/new.js" to "new",
            "data/entries.json" to "[]",
            "data/new_seed.json" to """{"fresh":true}""",
            "manifest.json" to manifest(
                "1.1.0",
                listOf("index.html", "manifest.json", "js/new.js"),
                listOf("data/entries.json", "data/new_seed.json")
            )
        )
        val v2Config = v1Config.copy(version = "1.1.0", commit = commit2, files = v2Assets.keys.sorted())
        ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = v2Config,
            openAsset = { path -> ByteArrayInputStream(v2Assets.getValue(path).toByteArray()) },
        )

        assertEquals("<h1>v2</h1>", File(record.workspaceDir, "index.html").readText())
        assertEquals("new", File(record.workspaceDir, "js/new.js").readText())
        assertFalse(File(record.workspaceDir, "js/old.js").exists())
        assertEquals("""[{"note":"user story"}]""", File(record.workspaceDir, "data/entries.json").readText())
        assertEquals("""{"fresh":true}""", File(record.workspaceDir, "data/new_seed.json").readText())
        assertEquals("""{"custom":1}""", File(record.workspaceDir, "data/custom.json").readText())
        assertTrue(File(record.directory, "update-backup/workspace/index.html").isFile)
        assertEquals("1.1.0", WorkspaceUpdater(record.directory).installed()?.version)
    }

    @Test
    fun newApkKeepsContentUpdatedPastItsBundleAtTheSameVersion() {
        val subappsRoot = temp.newFolder("subapps")
        val stageDir = temp.newFolder("stage")
        fun assets(page: String) = mapOf(
            "index.html" to page,
            "data/entries.json" to "[]",
            "manifest.json" to manifest("1.0.0", listOf("index.html", "manifest.json"), listOf("data/entries.json"))
        )
        fun launch(commit: String, time: Long, page: String) = assets(page).let { files ->
            ChimeraBundleInstaller.ensureInstalled(
                subappsRoot, stageDir, testConfig(files).copy(commit = commit, commitTime = time),
                openAsset = { path -> ByteArrayInputStream(files.getValue(path).toByteArray()) },
            )
        }
        val record = launch(commit1, 100, "bundled")
        // The page's files were updated in place to a commit made at 300.
        File(record.workspaceDir, "index.html").writeText("updated")
        val state = File(record.directory, "update-state.json")
        state.writeText(state.readText().replace(commit1, commit2))
        ContentUpdateRecord.write(record.directory, commit2, 300)

        launch("3".repeat(40), 200, "older bundle")
        assertEquals("updated", File(record.workspaceDir, "index.html").readText())
        assertEquals(commit2, WorkspaceUpdater(record.directory).installed()?.commit)

        launch("4".repeat(40), 400, "newer bundle")
        assertEquals("newer bundle", File(record.workspaceDir, "index.html").readText())
    }

    private fun testConfig(assets: Map<String, String>) = ChimeraConfig(
        appId = "com.example.test",
        subappUuid = uuid,
        name = "Test App",
        version = "1.0.0",
        commit = commit1,
        minimumHostLevel = 11,

        aiProviders = listOf("openrouter"),
        orientation = "any",
        settingsEntry = "integrated",
        files = assets.keys.sorted()
    )

    private val v1Assets = mapOf(
        "index.html" to "<h1>v1</h1>",
        "data/entries.json" to "[]",
        "manifest.json" to manifest("1.0.0", listOf("index.html", "manifest.json"), listOf("data/entries.json"))
    )

    @Test
    fun firstInstallInterruptedBeforeUpdaterInstallPublishesLibraryOnRetry() {
        val subappsRoot = temp.newFolder("subapps")
        val stageDir = temp.newFolder("stage")
        // State left when the process died after seeding index.html and manifest.json but before install.
        val workspace = File(subappsRoot, "$uuid/workspace").apply { mkdirs() }
        File(workspace, "index.html").writeText(v1Assets.getValue("index.html"))
        File(workspace, "manifest.json").writeText(v1Assets.getValue("manifest.json"))
        var hookCount = 0

        val record = ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = testConfig(v1Assets),
            openAsset = { path -> ByteArrayInputStream(v1Assets.getValue(path).toByteArray()) },
            onFirstInstall = { _, _ -> hookCount++ }
        )

        assertEquals(1, hookCount)
        assertNotNull(WorkspaceUpdater(record.directory).installed())
        assertEquals("[]", File(record.workspaceDir, "data/entries.json").readText())
        assertEquals(listOf(uuid), (LibraryIndex(File(subappsRoot, "index.json")).read() as LibraryState.Loaded).ids)
        assertEquals(uuid, File(subappsRoot, "migration_complete").readText())
    }

    @Test
    fun firstInstallInterruptedAfterUpdaterInstallCompletesMetadataOnRetry() {
        val subappsRoot = temp.newFolder("subapps")
        val stageDir = temp.newFolder("stage")
        val config = testConfig(v1Assets)
        var hookCount = 0
        val open = { path: String -> ByteArrayInputStream(v1Assets.getValue(path).toByteArray()) }

        val failure = runCatching {
            ChimeraBundleInstaller.ensureInstalled(
                subappsRoot = subappsRoot,
                stageDir = stageDir,
                config = config,
                openAsset = open,
                onFirstInstall = { _, _ -> hookCount++; error("process died") }
            )
        }.exceptionOrNull()
        assertNotNull(failure)
        assertFalse(File(subappsRoot, "migration_complete").exists())

        // Retry: the bundle is installed already, but the library step must still finish.
        ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = config,
            openAsset = open,
            onFirstInstall = { _, _ -> hookCount++ }
        )
        assertEquals(2, hookCount)
        assertEquals(listOf(uuid), (LibraryIndex(File(subappsRoot, "index.json")).read() as LibraryState.Loaded).ids)
        assertEquals(uuid, File(subappsRoot, "migration_complete").readText())

        // Once complete, later launches never rerun it.
        ChimeraBundleInstaller.ensureInstalled(
            subappsRoot = subappsRoot,
            stageDir = stageDir,
            config = config,
            openAsset = open,
            onFirstInstall = { _, _ -> hookCount++ }
        )
        assertEquals(2, hookCount)
    }
}
