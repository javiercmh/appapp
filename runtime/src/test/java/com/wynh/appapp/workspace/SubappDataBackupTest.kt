package com.wynh.appapp.workspace

import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SubappDataBackupTest {
    private val root: File = Files.createTempDirectory("data-backup").toFile()

    @After
    fun clean() {
        root.deleteRecursively()
    }

    private fun setupWorkspace(
        manifest: String = """
            {
              "name": "Demo App",
              "version": "1.0.0",
              "app2Update": {
                "appId": "com.example.demo",
                "minimumHostVersionCode": 11,
                "github": {"owner": "example", "repository": "demo"},
                "managedFiles": ["index.html", "manifest.json"],
                "seedFiles": ["data/records.json", "data/settings.json", "data/notes.txt"],
                "seedDefaults": {
                  "data/records.json": [],
                  "data/settings.json": {"theme": "dark"}
                }
              }
            }
        """.trimIndent(),
        records: String = """[{"id":1}]""",
        settings: String = """{"theme":"light"}"""
    ): File {
        val workspace = File(root, "workspace").apply { mkdirs() }
        File(workspace, "index.html").writeText("<!doctype html><html><body>demo</body></html>")
        File(workspace, "manifest.json").writeText(manifest)
        File(workspace, "data").mkdirs()
        File(workspace, "data/records.json").writeText(records)
        File(workspace, "data/settings.json").writeText(settings)
        File(workspace, "data/notes.txt").writeText("ignored plain text")
        return workspace
    }

    @Test
    fun exportIncludesOnlyJsonSeedsAndRoundTripsCleanly() {
        val workspace = setupWorkspace()
        assertTrue(SubappDataBackup.hasSeedJsonFiles(workspace))

        val exported = SubappDataBackup.exportBytes(workspace)
        assertEquals("Demo-App-backup.json", exported.fileName)

        val envelope = JsonParser.parseString(exported.bytes.toString(Charsets.UTF_8)).asJsonObject
        assertEquals(1, envelope.get("format").asInt)
        assertEquals("com.example.demo", envelope.get("appID").asString)
        val files = envelope.getAsJsonObject("files")
        assertEquals(setOf("data/records.json", "data/settings.json"), files.keySet())
        assertEquals("""[{"id":1}]""", files.get("data/records.json").asString)
        assertEquals("""{"theme":"light"}""", files.get("data/settings.json").asString)

        // Mutate workspace and restore exported bytes.
        File(workspace, "data/records.json").writeText("[]")
        File(workspace, "data/settings.json").writeText("{}")
        SubappDataBackup.importBytes(workspace, exported.bytes)

        assertEquals("""[{"id":1}]""", File(workspace, "data/records.json").readText())
        assertEquals("""{"theme":"light"}""", File(workspace, "data/settings.json").readText())
        assertEquals("ignored plain text", File(workspace, "data/notes.txt").readText())
    }

    @Test
    fun rejectsMismatchAppIdUndeclaredPathTypeMismatchAndTrailingJson() {
        val workspace = setupWorkspace()

        val wrongApp = """{"format":1,"appID":"com.other.app","files":{"data/records.json":"[]"}}"""
        assertTrue(runCatching { SubappDataBackup.importBytes(workspace, wrongApp.toByteArray()) }.isFailure)

        val undeclared = """{"format":1,"appID":"com.example.demo","files":{"index.html":"{}"}}"""
        assertTrue(runCatching { SubappDataBackup.importBytes(workspace, undeclared.toByteArray()) }.isFailure)

        val typeMismatch = """{"format":1,"appID":"com.example.demo","files":{"data/records.json":"{\"not\":\"an array\"}"}}"""
        assertTrue(runCatching { SubappDataBackup.importBytes(workspace, typeMismatch.toByteArray()) }.isFailure)

        val trailing = """{"format":1,"appID":"com.example.demo","files":{"data/records.json":"[] {}"}}"""
        assertTrue(runCatching { SubappDataBackup.importBytes(workspace, trailing.toByteArray()) }.isFailure)

        // Original files must remain untouched after rejected imports.
        assertEquals("""[{"id":1}]""", File(workspace, "data/records.json").readText())
    }

    @Test
    fun validatesTopLevelTypeAgainstExternalSeedReaderWhenSeedDefaultsOmitted() {
        val manifest = """
            {
              "name": "No Defaults",
              "version": "1.0.0",
              "app2Update": {
                "appId": "com.example.nodefaults",
                "minimumHostVersionCode": 11,
                "github": {"owner": "example", "repository": "demo"},
                "managedFiles": ["index.html", "manifest.json"],
                "seedFiles": ["data/records.json"]
              }
            }
        """.trimIndent()
        val workspace = setupWorkspace(manifest = manifest)
        val wrongType = """{"format":1,"appID":"com.example.nodefaults","files":{"data/records.json":"{}"}}"""
        assertTrue(runCatching {
            SubappDataBackup.importBytes(workspace, wrongType.toByteArray()) { path ->
                if (path == "data/records.json") "[]" else null
            }
        }.isFailure)

        val valid = """{"format":1,"appID":"com.example.nodefaults","files":{"data/records.json":"[{\"ok\":true}]"}}"""
        SubappDataBackup.importBytes(workspace, valid.toByteArray()) { path ->
            if (path == "data/records.json") "[]" else null
        }
        assertEquals("""[{"ok":true}]""", File(workspace, "data/records.json").readText())
    }

    @Test
    fun hasSeedJsonFilesReturnsFalseWithoutMetadataOrJsonSeeds() {
        val workspace = File(root, "plain").apply { mkdirs() }
        File(workspace, "manifest.json").writeText("""{"name":"Plain","version":"1.0.0"}""")
        assertFalse(SubappDataBackup.hasSeedJsonFiles(workspace))
    }
}
