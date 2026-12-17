package com.wynh.appapp.workspace

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.wynh.appapp.updates.safePath
import java.io.File
import java.io.StringReader
import java.nio.charset.StandardCharsets

/**
 * Cross-platform v1 data-only JSON backup for a single subapp.
 * Covers only `.json` files declared in `manifest.json → app2Update.seedFiles`,
 * never app code, binary assets, credentials, or capability permissions.
 */
object SubappDataBackup {
    const val FORMAT = 1
    const val MAX_BACKUP_BYTES = 96 * 1024 * 1024
    const val MAX_FILE_BYTES = 16 * 1024 * 1024
    private val APP_ID_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._-]{2,127}")

    data class Spec(
        val appId: String,
        val appName: String,
        val seedJsonPaths: Set<String>,
        val seedDefaults: JsonObject?
    )

    data class ExportResult(val fileName: String, val bytes: ByteArray)

    /**
     * A backup file that cannot be restored, with a stable [code] a subapp can explain in its own language:
     * `too_large`, `invalid_file` (not UTF-8 strict JSON, wrong shape or entries), `unsupported_format`,
     * `wrong_app` (another app's backup), `empty` (no files) or `unavailable` (the app declares no data files).
     */
    class BackupFileException(val code: String, message: String) : IllegalArgumentException(message)

    private fun reject(code: String, message: String): Nothing = throw BackupFileException(code, message)

    fun hasSeedJsonFiles(workspaceDir: File): Boolean =
        runCatching { readSpec(workspaceDir).seedJsonPaths.isNotEmpty() }.getOrDefault(false)

    fun suggestedFileName(workspaceDir: File): String {
        val name = runCatching {
            parseStrictJson(File(workspaceDir, "manifest.json").readText(StandardCharsets.UTF_8))
                .asJsonObject.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        }.getOrNull().orEmpty()
        val safe = name.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.', '_').take(80)
        return if (safe.isEmpty()) "Backup.json" else "$safe-backup.json"
    }

    fun readSpec(workspaceDir: File): Spec {
        val manifestFile = WorkspaceFiles(workspaceDir).file("manifest.json")
        val manifest = parseStrictJson(manifestFile.readText(Charsets.UTF_8)).asJsonObject
        val update = manifest.get("app2Update")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalArgumentException("This app does not declare data backup metadata.")
        val appIdElem = update.get("appId")
        val appId = if (appIdElem != null && appIdElem.isJsonPrimitive && appIdElem.asJsonPrimitive.isString) {
            appIdElem.asString.trim()
        } else ""
        require(APP_ID_REGEX.matches(appId)) { "Invalid publisher app ID." }
        val seedsArray = update.get("seedFiles")?.takeIf { it.isJsonArray }?.asJsonArray
        val seedJsonPaths = linkedSetOf<String>()
        if (seedsArray != null) {
            for (elem in seedsArray) {
                require(elem.isJsonPrimitive && elem.asJsonPrimitive.isString) { "Invalid seed path." }
                val path = safePath(elem.asString)
                if (path.endsWith(".json")) seedJsonPaths += path
            }
        }
        val seedDefaults = update.get("seedDefaults")?.takeIf { it.isJsonObject }?.asJsonObject
        val appName = manifest.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim().orEmpty()
        return Spec(
            appId = appId,
            appName = appName,
            seedJsonPaths = seedJsonPaths,
            seedDefaults = seedDefaults
        )
    }

    fun exportBytes(workspaceDir: File): ExportResult =
        WorkspaceOperations.run(workspaceDir, replacement = false) {
            val spec = readSpec(workspaceDir)
            require(spec.seedJsonPaths.isNotEmpty()) { "This app has no JSON data files to back up." }
            val source = WorkspaceFiles(workspaceDir)
            val files = JsonObject()
            for (path in spec.seedJsonPaths) {
                val target = source.file(path)
                when {
                    target.isFile -> files.addProperty(path, source.readText(path, MAX_FILE_BYTES.toLong()))
                    spec.seedDefaults?.has(path) == true -> files.addProperty(path, spec.seedDefaults.get(path).toString())
                }
            }
            require(files.size() > 0) { "No data files were found to export." }
            val payload = JsonObject().apply {
                addProperty("format", FORMAT)
                addProperty("appID", spec.appId)
                add("files", files)
            }.toString().toByteArray(StandardCharsets.UTF_8)
            require(payload.size <= MAX_BACKUP_BYTES) { "Backup exceeds maximum size." }
            ExportResult(suggestedFileName(workspaceDir), payload)
        }

    fun prepareImport(
        workspaceDir: File,
        bytes: ByteArray,
        defaultSeedReader: ((String) -> String?)? = null
    ): Map<String, String> {
        if (bytes.size > MAX_BACKUP_BYTES) reject("too_large", "Backup file is too large.")
        val textUtf8 = WorkspaceFiles.decodeUtf8(bytes) ?: reject("invalid_file", "Backup file must be valid UTF-8.")
        val root = try { parseStrictJson(textUtf8) } catch (e: BackupFileException) { throw e } catch (e: Exception) { reject("invalid_file", e.message ?: "Backup file is not valid JSON.") }
        if (!root.isJsonObject) reject("invalid_file", "Backup file must be a JSON object.")
        val backup = root.asJsonObject
        val formatElem = backup.get("format")
        if (!(formatElem != null && formatElem.isJsonPrimitive && formatElem.asJsonPrimitive.isNumber &&
                formatElem.asNumber.toDouble() == FORMAT.toDouble())
        ) reject("unsupported_format", "Unsupported backup format.")
        val spec = readSpec(workspaceDir)
        if (spec.seedJsonPaths.isEmpty()) reject("unavailable", "This app has no restorable JSON data files.")
        val backupAppId = backup.get("appID")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        if (backupAppId != spec.appId) reject("wrong_app", "Backup belongs to a different app.")
        val files = backup.get("files")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: reject("empty", "Backup contains no files.")
        if (files.size() == 0) reject("empty", "Backup contains no files.")

        val changes = linkedMapOf<String, String>()
        for ((path, entry) in files.entrySet()) {
            if (path !in spec.seedJsonPaths) reject("invalid_file", "Backup path is not a declared data file: $path")
            if (!(entry.isJsonPrimitive && entry.asJsonPrimitive.isString)) reject("invalid_file", "Invalid backup entry for $path.")
            val raw = entry.asString
            if (raw.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) reject("too_large", "File is too large: $path")
            val parsed = try { parseStrictJson(raw) } catch (e: BackupFileException) { throw e } catch (e: Exception) { reject("invalid_file", e.message ?: "Invalid JSON in $path.") }
            if (!(parsed.isJsonArray || parsed.isJsonObject)) reject("invalid_file", "Data file must be a JSON object or array: $path")

            val expected = expectedTopLevelType(workspaceDir, spec, path, defaultSeedReader)
            if (expected != null) {
                if (!((parsed.isJsonArray && expected.isJsonArray) || (parsed.isJsonObject && expected.isJsonObject)))
                    reject("invalid_file", "JSON structure does not match expected type for $path.")
            }
            changes[path] = raw
        }
        return changes
    }

    /** Caller holds a replacement reservation on [workspaceDir]. */
    fun applyPreparedImport(workspaceDir: File, changes: Map<String, String>) {
        WorkspaceOperations.replace(workspaceDir) { staged ->
            WorkspaceFiles.copyTree(workspaceDir, staged)
            val destination = WorkspaceFiles(staged)
            changes.forEach { (path, text) -> destination.writeText(path, text) }
        }
    }

    fun importBytes(
        workspaceDir: File,
        bytes: ByteArray,
        defaultSeedReader: ((String) -> String?)? = null
    ) {
        val changes = prepareImport(workspaceDir, bytes, defaultSeedReader)
        WorkspaceOperations.run(workspaceDir, replacement = true) {
            applyPreparedImport(workspaceDir, changes)
        }
    }

    private fun parseStrictJson(text: String): JsonElement {
        val reader = JsonReader(StringReader(text)).apply { strictness = Strictness.STRICT }
        val element = JsonParser.parseReader(reader)
        require(!element.isJsonNull && reader.peek() == JsonToken.END_DOCUMENT) { "Trailing characters or null JSON value." }
        return element
    }

    private fun expectedTopLevelType(
        workspaceDir: File,
        spec: Spec,
        path: String,
        defaultSeedReader: ((String) -> String?)?
    ): JsonElement? {
        if (spec.seedDefaults?.has(path) == true) {
            val value = spec.seedDefaults.get(path)
            if (value.isJsonArray || value.isJsonObject) return value
        }
        val externalSeed = defaultSeedReader?.invoke(path)
        if (externalSeed != null) {
            return runCatching { parseStrictJson(externalSeed) }.getOrNull()
        }
        val existing = runCatching { WorkspaceFiles(workspaceDir).file(path) }.getOrNull()
        if (existing != null && existing.isFile) {
            return runCatching { parseStrictJson(existing.readText(Charsets.UTF_8)) }.getOrNull()
        }
        return null
    }
}
