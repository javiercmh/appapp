package com.wynh.appapp.updates

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateTransactionRegressionTest {
    @get:Rule val temp = TemporaryFolder()
    private val sha1 = "a".repeat(40)
    private val sha2 = "b".repeat(40)

    private fun write(root: File, path: String, value: String) { val f = File(root, path); f.parentFile!!.mkdirs(); f.writeText(value) }

    private fun packageFiles(version: String, publisher: String = "test.publisher", extra: String = "js/app.js"): Pair<UpdatePackage, File> {
        val files = temp.newFolder()
        val manifest = """{"version":"$version","app2Update":{"appId":"$publisher","minimumHostVersionCode":3,"github":{"owner":"test","repository":"app","branch":"main"},"managedFiles":["index.html","manifest.json","$extra"],"seedFiles":[]}}"""
        write(files, "manifest.json", manifest); write(files, "index.html", "version $version"); write(files, extra, "code $version")
        return UpdatePackage.parse(manifest) to files
    }

    private fun workspace(): File = temp.newFolder().also { write(it, "workspace/index.html", "old"); write(it, "workspace/data/records.json", "user records") }


    @Test fun ordinaryUpdateInstallsNewCode() {
        val root = workspace(); val engine = WorkspaceUpdater(root)
        val (v1, f1) = packageFiles("1"); engine.install(v1, f1, sha1, 3)
        val (v2, f2) = packageFiles("2"); engine.install(v2, f2, sha2, 3)
        assertEquals("version 2", File(root, "workspace/index.html").readText())
    }

    @Test fun publisherIdentityChangeRequiresAcceptance() {
        val root = workspace(); val engine = WorkspaceUpdater(root)
        val (v1, f1) = packageFiles("1"); engine.install(v1, f1, sha1, 3)
        val (other, otherFiles) = packageFiles("2", publisher = "other.publisher")
        // The review dialog previews with the mismatch accepted; Cancel then stops there.
        assertNotNull(engine.identityMismatch(other))
        engine.preview(other, otherFiles, acceptMismatch = true)
        assertThrows(IllegalArgumentException::class.java) { engine.install(other, otherFiles, sha2, 3) }
        assertEquals("version 1", File(root, "workspace/index.html").readText())
        assertEquals("test.publisher", engine.installed()!!.appId)
        // "Update anyway".
        engine.install(other, otherFiles, sha2, 3, acceptMismatch = true)
        assertEquals("other.publisher", engine.installed()!!.appId)
        assertEquals("version 2", File(root, "workspace/index.html").readText())
    }

    @Test fun failedUpdateLeavesOldCodeAndDataUntouched() {
        val root = workspace(); val engine = WorkspaceUpdater(root)
        val (v1, f1) = packageFiles("1"); engine.install(v1, f1, sha1, 3)
        File(root, "workspace/js/new.js").mkdirs() // a user directory blocks the package file, failing after the backup
        val (v2, f2) = packageFiles("2", extra = "js/new.js")
        assertTrue(runCatching { engine.install(v2, f2, sha2, 3) }.isFailure)
        assertEquals("version 1", File(root, "workspace/index.html").readText())
        assertEquals("user records", File(root, "workspace/data/records.json").readText())
        assertEquals("1", engine.installed()!!.version)
    }

    @Test fun interruptedUpdateRecoveryRestoresCode() {
        val root = workspace(); val engine = WorkspaceUpdater(root)
        val (v1, f1) = packageFiles("1"); engine.install(v1, f1, sha1, 3)
        // Simulate a crash mid-activation: the journal exists and the workspace holds half-written code.
        File(root, "update-journal").writeText("recover")
        write(root, "workspace/index.html", "half written")
        WorkspaceUpdater(root).recover()
        assertEquals("old", File(root, "workspace/index.html").readText())
        assertFalse(File(root, "update-journal").exists())
    }

}
