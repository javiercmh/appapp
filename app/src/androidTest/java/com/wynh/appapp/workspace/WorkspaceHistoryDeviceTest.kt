package com.wynh.appapp.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Disposable cache directories only; never a user subapp. */
@RunWith(AndroidJUnit4::class)
class WorkspaceHistoryDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun withApp(block: (appDirectory: File, workspace: File) -> Unit) {
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "history-").toFile()
        try {
            val workspace = File(directory, "workspace").apply { mkdirs() }
            File(workspace, "index.html").writeText("<h1>v1</h1>")
            block(directory, workspace)
        } finally { directory.deleteRecursively() }
    }

    @Test fun aNonUtf8TextFileDoesNotBlockVersioningAndSurvivesRestore() = withApp { directory, workspace ->
        val windows1252 = byteArrayOf(0x63, 0xE9.toByte(), 0x0A)
        File(workspace, "legacy.csv").writeBytes(windows1252)
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        val first = history.saveSnapshot(manager, "first")
        assertNotNull("one undecodable file must not make saving history fail", first)
        assertFalse("legacy.csv" in first!!.files)
        assertTrue(manager.writeFile("index.html", "<h1>v2</h1>"))
        assertNotNull(history.saveSnapshot(manager, "second"))
        assertTrue(history.restoreSnapshot(first.id, manager))
        assertEquals("<h1>v1</h1>", File(workspace, "index.html").readText())
        assertArrayEquals(windows1252, File(workspace, "legacy.csv").readBytes())
    }

    @Test fun damagedHistoryIsKeptAsideAndSavingContinues() = withApp { directory, workspace ->
        val damaged = "[{\"id\":"
        File(directory, "workspace_history.json").writeText(damaged)
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        assertNotNull("a damaged history file must not block saving", history.saveSnapshot(manager, "after damage"))
        val aside = directory.listFiles()!!.single { it.name.startsWith("workspace_history.damaged-") }
        assertEquals("the damaged bytes are retained", damaged, aside.readText())
        assertEquals(1, history.loadUserSnapshots().size)
    }

    @Test fun legacySingleFileHistoryIsConvertedAndStaysRestorable() = withApp { directory, workspace ->
        val legacy = org.json.JSONArray().apply {
            put(org.json.JSONObject().put("id", "snap_new").put("timestamp", 2000L).put("formattedTime", "new").put("label", "Newer")
                .put("files", org.json.JSONObject().put("index.html", "<h1>new</h1>").put("data/s.json", "[1]")))
            put(org.json.JSONObject().put("id", "snap_old").put("timestamp", 1000L).put("formattedTime", "old").put("label", "Older")
                .put("files", org.json.JSONObject().put("index.html", "<h1>old é</h1>").put("data/s.json", "[1]")))
        }
        File(directory, "workspace_history.json").writeText(legacy.toString())
        File(directory, "workspace_initial_snapshot.json").writeText(org.json.JSONObject().put("id", WorkspaceHistoryManager.INITIAL_SNAPSHOT_ID)
            .put("timestamp", 0L).put("formattedTime", "Initial Version").put("label", "Starter Template")
            .put("files", org.json.JSONObject().put("index.html", "<h1>first</h1>")).toString())
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)

        val snapshots = history.getSnapshots()
        assertEquals(listOf("snap_new", "snap_old", WorkspaceHistoryManager.INITIAL_SNAPSHOT_ID), snapshots.map { it.id })
        assertEquals(listOf("Newer", "Older", "Starter Template"), snapshots.map { it.label })
        assertEquals("<h1>old é</h1>", snapshots[1].files["index.html"])
        assertFalse(File(directory, "workspace_history.json").exists())
        assertFalse(File(directory, "workspace_initial_snapshot.json").exists())
        // The unchanged data file is stored once.
        assertEquals(snapshots[0].digests["data/s.json"], snapshots[1].digests["data/s.json"])
        assertEquals(4, File(directory, "history/blobs").list()!!.size)

        assertTrue(history.restoreSnapshot("snap_old", manager))
        assertEquals("<h1>old é</h1>", File(workspace, "index.html").readText())
        assertTrue(history.restoreSnapshot(WorkspaceHistoryManager.INITIAL_SNAPSHOT_ID, manager))
        assertEquals("<h1>first</h1>", File(workspace, "index.html").readText())
    }

    @Test fun unchangedLargeFilesAreStoredOnceAndPrunedBlobsAreRemoved() = withApp { directory, workspace ->
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        File(workspace, "data").mkdirs()
        File(workspace, "data/stories.json").writeText("[" + (0 until 20_000).joinToString(",") { "\"story $it\"" } + "]")
        val size = File(workspace, "data/stories.json").length()
        for (i in 1..4) {
            File(workspace, "index.html").writeText("<h1>v$i</h1>")
            assertNotNull(history.saveSnapshot(manager, "v$i"))
        }
        val blobs = File(directory, "history/blobs")
        val stored = blobs.listFiles()!!.sumOf { it.length() }
        assertTrue("the data file is stored once, not per version", stored < size * 2)
        assertTrue(File(directory, "history/versions.json").length() < 10_000)

        history.pruneToMax(1)
        assertEquals(1, history.loadUserSnapshots().size)
        val referenced = history.loadUserSnapshots().flatMap { it.digests.values }.toSet()
        assertEquals(referenced, blobs.list()!!.toSet())
    }

    @Test fun aMissingBlobFailsRestoreWithoutChangingTheWorkspace() = withApp { directory, workspace ->
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        val first = history.saveSnapshot(manager, "first")!!
        File(workspace, "index.html").writeText("<h1>v2</h1>")
        File(directory, "history/blobs/${first.digests.getValue("index.html")}").delete()
        assertFalse(history.restoreSnapshot(first.id, manager))
        assertEquals("<h1>v2</h1>", File(workspace, "index.html").readText())
    }

    @Test fun aDamagedIndexIsKeptAsideWithItsBlobs() = withApp { directory, workspace ->
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        val first = history.saveSnapshot(manager, "first")!!
        File(directory, "history/versions.json").writeText("[{\"id\":")
        File(workspace, "index.html").writeText("<h1>v2</h1>")
        assertNotNull(history.saveSnapshot(manager, "after damage"))
        assertEquals(1, history.loadUserSnapshots().size)
        assertTrue(File(directory, "history").list()!!.any { it.startsWith("versions.damaged-") })
        assertTrue("blobs named only by the damaged index are kept", File(directory, "history/blobs/${first.digests.getValue("index.html")}").isFile)
    }

    @Test fun anInterruptedConversionDoesNotDuplicateVersions() = withApp { directory, _ ->
        val legacy = org.json.JSONArray().put(org.json.JSONObject().put("id", "snap_a").put("timestamp", 1000L).put("formattedTime", "a").put("label", "A")
            .put("files", org.json.JSONObject().put("index.html", "<h1>a</h1>"))).toString()
        File(directory, "workspace_history.json").writeText(legacy)
        assertEquals(1, WorkspaceHistoryManager(context, appDirectory = directory).loadUserSnapshots().size)
        // The process died after the new index was written and before the former file was removed.
        File(directory, "workspace_history.json").writeText(legacy)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        assertEquals(listOf("snap_a"), history.loadUserSnapshots().map { it.id })
        assertFalse(File(directory, "workspace_history.json").exists())
    }

    @Test fun conversionKeepsADamagedNewIndexAside() = withApp { directory, _ ->
        val damaged = "[{\"id\":"
        File(directory, "history").mkdirs()
        File(directory, "history/versions.json").writeText(damaged)
        File(directory, "workspace_history.json").writeText("[]")
        assertTrue(WorkspaceHistoryManager(context, appDirectory = directory).loadUserSnapshots().isEmpty())
        assertEquals(damaged, File(directory, "history").listFiles()!!.single { it.name.startsWith("versions.damaged-") }.readText())
    }

    @Test fun aDamagedInitialVersionIsKeptAsideWithItsBlobs() = withApp { directory, workspace ->
        val manager = WorkspaceManager(context, workspaceDir = workspace)
        val history = WorkspaceHistoryManager(context, appDirectory = directory)
        assertTrue(history.captureInitialVersion(manager, "first"))
        val blob = File(directory, "history/blobs").listFiles()!!.single()
        File(directory, "history/initial.json").writeText("{\"id\":")
        File(workspace, "index.html").writeText("<h1>v2</h1>")
        assertNotNull(history.saveSnapshot(manager, "after damage"))
        assertTrue("content named only by the damaged initial version is kept", blob.isFile)
        assertTrue(File(directory, "history").list()!!.any { it.startsWith("initial.damaged-") })
        history.ensureInitialVersion(manager)
        assertTrue(history.getSnapshots().any { it.id == WorkspaceHistoryManager.INITIAL_SNAPSHOT_ID })
        assertTrue(blob.isFile)
    }
}
