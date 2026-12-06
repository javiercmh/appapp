package com.wynh.appapp.workspace

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import com.wynh.appapp.settings.AppSettingsManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One saved version. [digests] maps each captured path to the SHA-256 of its UTF-8 bytes; the
 * text itself is read from the blob store only when [files] is first used (restore, tests), so
 * listing versions never loads file contents.
 */
class WorkspaceSnapshot(
    val id: String,
    val timestamp: Long,
    val formattedTime: String,
    val label: String,
    val digests: Map<String, String>,
    private val load: (String) -> String
) {
    val fileCount: Int get() = digests.size
    val files: Map<String, String> by lazy { digests.mapValuesTo(linkedMapOf()) { (_, digest) -> load(digest) } }
}

/**
 * Manages version snapshots of the workspace (FIFO user versions + permanent initial version).
 * Allows users to inspect and revert to previous states of their app.
 *
 * Storage, below `<app>/history/`: `versions.json` (newest first) and `initial.json` hold only
 * metadata and path-to-digest maps; `blobs/<sha256>` holds each distinct file content once. A file
 * that did not change between versions costs nothing more, and no step parses every stored
 * version's contents. Blobs are written before the index that references them and removed once
 * no index references them. The former single-file format is converted on first use.
 */
class WorkspaceHistoryManager(
    private val context: Context,
    private val onLogListener: ((String) -> Unit)? = null,
    private val appDirectory: File
) {
    private val legacyHistoryFile = File(appDirectory, "workspace_history.json")
    private val legacyInitialFile = File(appDirectory, "workspace_initial_snapshot.json")
    private val historyDirectory = File(appDirectory, "history")
    private val blobDirectory = File(historyDirectory, "blobs")
    private val versionsFile = File(historyDirectory, "versions.json")
    private val initialFile = File(historyDirectory, "initial.json")
    private val timeFormat = SimpleDateFormat("HH:mm:ss (MMM d)", Locale.getDefault())
    private val settingsManager = AppSettingsManager(context)
    private val lock = com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(File(appDirectory, "workspace"))

    companion object {
        const val INITIAL_SNAPSHOT_ID = "initial_subapp_snapshot"
        private val DIGEST = Regex("[0-9a-f]{64}")
    }

    private fun log(message: String) {
        onLogListener?.invoke(message)
    }

    /**
     * Loads dynamic user snapshots from disk, newest first.
     */
    fun loadUserSnapshots(): List<WorkspaceSnapshot> = synchronized(lock) {
        migrateLegacy()
        if (!versionsFile.isFile) return emptyList()
        return try {
            val array = JSONArray(versionsFile.readText(StandardCharsets.UTF_8))
            (0 until array.length()).map { parseEntry(array.getJSONObject(it)) }.sortedByDescending { it.timestamp }
        } catch (e: org.json.JSONException) {
            setAside(versionsFile, e)
            emptyList()
        } catch (e: Exception) {
            log("[History Error] Failed to read snapshots: ${e.message}")
            throw IllegalStateException("Version history could not be read; existing history was kept", e)
        }
    }

    /**
     * Unparseable history must not block saving, but its bytes are never discarded: the file is
     * renamed beside itself and a new list starts. Read errors still propagate untouched.
     */
    private fun setAside(file: File, cause: Exception) {
        val aside = File(file.parentFile, "${file.nameWithoutExtension}.damaged-${System.currentTimeMillis()}.json")
        check(file.renameTo(aside)) { "Version history is damaged and could not be set aside" }
        log("[History Error] Version history was unreadable (${cause.message}); kept as ${aside.name} and started a new list")
    }

    /** Captures the immutable first version for this subapp. */
    fun captureInitialVersion(
        workspaceManager: WorkspaceManager,
        label: String,
        replaceExisting: Boolean = false
    ): Boolean = synchronized(lock) {
        migrateLegacy()
        if (initialFile.isFile && !replaceExisting) return true
        return try {
            val digests = captureWorkspace(workspaceManager)
            if (digests.isEmpty()) return false
            writeAtomically(initialFile, entryJson(INITIAL_SNAPSHOT_ID, 0L, "Initial Version", label, digests).toString())
            collectGarbage()
            true
        } catch (e: Exception) {
            log("[History Error] Failed to save initial version: ${e.message}")
            false
        }
    }

    /** Adds a baseline for subapps created before initial versions were persisted. */
    fun ensureInitialVersion(workspaceManager: WorkspaceManager) = synchronized(lock) {
        migrateLegacy()
        if (!initialFile.isFile) {
            captureInitialVersion(workspaceManager, "Baseline captured for existing app")
        }
    }

    /** Returns user snapshots plus this subapp's permanent initial version, when available. */
    fun getSnapshots(): List<WorkspaceSnapshot> = synchronized(lock) {
        val users = loadUserSnapshots()
        return users + listOfNotNull(readInitial())
    }

    /**
     * Captures current workspace files and stores a new snapshot (respecting configured max retention limit).
     */
    fun saveSnapshot(workspaceManager: WorkspaceManager, label: String = "Run Snapshot"): WorkspaceSnapshot? = synchronized(lock) {
        return try {
            val existing = loadUserSnapshots().toMutableList()
            val digests = captureWorkspace(workspaceManager)
            if (digests.isEmpty()) return null

            // Identical to the latest snapshot: keep the list as it is.
            existing.firstOrNull()?.let { latest ->
                if (latest.digests == digests) {
                    log("[History] Current workspace identical to latest snapshot; skipping duplicate.")
                    return latest
                }
            }

            val timestamp = System.currentTimeMillis()
            val snapshot = WorkspaceSnapshot("snap_${java.util.UUID.randomUUID()}", timestamp, timeFormat.format(Date(timestamp)), label, digests, ::readBlob)
            existing.add(0, snapshot)
            val maxSnapshots = settingsManager.maxHistorySnapshots.coerceIn(1, 20)
            while (existing.size > maxSnapshots) existing.removeAt(existing.lastIndex)
            writeVersions(existing)
            collectGarbage()

            log("[History] Saved version snapshot '${snapshot.formattedTime}' (${existing.size}/$maxSnapshots stored)")
            snapshot
        } catch (e: Exception) {
            log("[History Error] Failed to save snapshot: ${e.message}")
            null
        }
    }

    /**
     * Prunes stored snapshots when the user lowers the retention setting.
     */
    fun pruneToMax(maxCount: Int) = synchronized(lock) {
        val existing = loadUserSnapshots().toMutableList()
        if (existing.size > maxCount) {
            while (existing.size > maxCount.coerceIn(1, 20)) existing.removeAt(existing.lastIndex)
            writeVersions(existing)
            collectGarbage()
            log("[History] Pruned snapshots to max limit $maxCount")
        }
    }

    /**
     * Wipes all user snapshots from disk; the initial version stays.
     */
    fun clearAllHistory(): Boolean = synchronized(lock) {
        return try {
            migrateLegacy()
            val deleted = !versionsFile.exists() || versionsFile.delete()
            if (deleted) collectGarbage()
            log("[History] Cleared all history snapshots: $deleted")
            deleted
        } catch (e: Exception) {
            log("[History Error] Failed to clear history: ${e.message}")
            false
        }
    }

    /**
     * Restores captured text files, optionally limiting changes to known app files.
     */
    fun restoreSnapshot(snapshotId: String, workspaceManager: WorkspaceManager, includePersonalFiles: Boolean = true): Boolean = synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(workspaceManager.workspaceDir)) {
        return@synchronized try {
            val target = getSnapshots().find { it.id == snapshotId } ?: run {
                log("[History Error] Snapshot '$snapshotId' not found.")
                return@synchronized false
            }
            // Every blob must still be readable before anything is changed.
            val files = target.files

            check(saveSnapshot(workspaceManager, "Before restoring ${target.formattedTime}") != null) {
                "Could not save current version before restore"
            }

            val paths = if (includePersonalFiles) null else workspaceManager.appFilePaths(appDirectory, files["manifest.json"])
            val result = WorkspaceOperations.restoreText(workspaceManager.workspaceDir, files, paths)
            if (result.keptUnreadable.isNotEmpty()) log("[History] Left untouched (not valid UTF-8 text): ${result.keptUnreadable.joinToString()}")
            if (result.ignoredEntries.isNotEmpty()) log("[History] Skipped snapshot entries of unsupported types: ${result.ignoredEntries.joinToString()}")

            log("[History] Successfully restored snapshot from ${target.formattedTime}")
            true
        } catch (e: Exception) {
            log("[History Error] Failed to restore snapshot: ${e.message}")
            false
        }
    }

    // --- Capture and blob store ---

    /**
     * Stores each versioned text file of the workspace as a blob (if not already present) and
     * returns path to digest. Files are read one at a time and never decoded into strings.
     */
    private fun captureWorkspace(workspaceManager: WorkspaceManager): Map<String, String> {
        val digests = linkedMapOf<String, String>()
        val root = workspaceManager.workspaceDir
        for (file in WorkspaceFiles.regularFiles(root)) {
            val name = file.relativeTo(root).invariantSeparatorsPath
            // History stores text; binary assets remain untouched on disk and outside snapshots.
            if (!WorkspaceFiles.isHistoryText(name)) continue
            // A text-named file that is not valid UTF-8 (a Windows-1252 CSV, say) cannot be restored
            // as text. It stays on disk, and restore leaves it alone, so it must not block saving.
            val bytes = if (WorkspaceFiles.normalize(name) == name) file.readBytes() else null
            if (bytes == null || !WorkspaceFiles.isValidUtf8(bytes)) {
                log("[History] Not versioned (not valid UTF-8 text or unsupported name): $name")
                continue
            }
            digests[name] = storeBlob(bytes)
        }
        return digests
    }

    private fun storeBlob(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val blob = File(blobDirectory, digest)
        if (!blob.isFile || blob.length() != bytes.size.toLong()) WorkspaceFiles.atomicWrite(blob, bytes)
        return digest
    }

    private fun readBlob(digest: String): String {
        require(DIGEST.matches(digest)) { "Invalid history entry" }
        val blob = File(blobDirectory, digest)
        check(blob.isFile) { "Version history is missing a stored file" }
        return String(blob.readBytes(), StandardCharsets.UTF_8)
    }

    /** Deletes blobs that neither the version list nor the initial version references. */
    private fun collectGarbage() {
        val referenced = HashSet<String>()
        loadUserSnapshots().forEach { referenced += it.digests.values }
        val initial = readInitial()
        if (initial == null && initialFile.isFile) return // unreadable for now, so its blobs are unknown
        initial?.let { referenced += it.digests.values }
        // A damaged index that was set aside (perhaps just now) may still name blobs; keep them all rather than guess.
        if (historyDirectory.list()?.any { it.contains(".damaged-") } == true) return
        blobDirectory.listFiles()?.forEach { blob ->
            if (blob.name !in referenced) blob.delete()
        }
    }

    // --- Index files ---

    private fun writeVersions(snapshots: List<WorkspaceSnapshot>) {
        val array = JSONArray()
        snapshots.forEach { array.put(entryJson(it.id, it.timestamp, it.formattedTime, it.label, it.digests)) }
        writeAtomically(versionsFile, array.toString())
    }

    private fun readInitial(): WorkspaceSnapshot? {
        migrateLegacy()
        if (!initialFile.isFile) return null
        return try {
            parseEntry(JSONObject(initialFile.readText(StandardCharsets.UTF_8)))
        } catch (e: org.json.JSONException) {
            setAside(initialFile, e)
            null
        } catch (e: Exception) {
            log("[History Error] Failed to read initial version: ${e.message}")
            null
        }
    }

    private fun entryJson(id: String, timestamp: Long, formattedTime: String, label: String, digests: Map<String, String>) = JSONObject().apply {
        put("id", id)
        put("timestamp", timestamp)
        put("formattedTime", formattedTime)
        put("label", label)
        put("files", JSONObject().apply { digests.forEach { (name, digest) -> put(name, digest) } })
    }

    private fun parseEntry(obj: JSONObject): WorkspaceSnapshot {
        val filesObj = obj.getJSONObject("files")
        val digests = linkedMapOf<String, String>()
        filesObj.keys().forEach { key -> digests[key] = filesObj.getString(key).also { require(DIGEST.matches(it)) { "Invalid history entry" } } }
        val timestamp = obj.optLong("timestamp", 0L)
        return WorkspaceSnapshot(
            obj.getString("id"), timestamp, obj.optString("formattedTime", timeFormat.format(Date(timestamp))),
            obj.optString("label", "Snapshot"), digests, ::readBlob
        )
    }

    // --- Former single-file format ---

    /**
     * Converts `workspace_history.json` and `workspace_initial_snapshot.json`, which embedded every
     * file's text, into the blob store. Streams one file content at a time; the legacy file is
     * removed only after the new index that replaces it was written. A legacy file that cannot be
     * parsed is set aside as before.
     */
    private fun migrateLegacy() {
        if (legacyHistoryFile.isFile) {
            val entries = try { readLegacy(legacyHistoryFile, list = true) } catch (e: Exception) { if (isCorruption(e)) null else throw e }
            if (entries == null) setAside(legacyHistoryFile, IllegalStateException("unparseable"))
            else {
                // An interrupted earlier conversion may have left its versions in the new index already.
                val current = if (!versionsFile.isFile) emptyList() else try {
                    JSONArray(versionsFile.readText(StandardCharsets.UTF_8)).let { list -> (0 until list.length()).map(list::getJSONObject) }
                } catch (e: org.json.JSONException) {
                    setAside(versionsFile, e)
                    emptyList()
                }
                val known = current.map { it.optString("id") }.toSet()
                val merged = entries.filter { it.getString("id") !in known }.sortedByDescending { it.optLong("timestamp", 0L) }
                val array = JSONArray()
                (current + merged).forEach { array.put(it) }
                writeAtomically(versionsFile, array.toString())
                check(legacyHistoryFile.delete()) { "Could not remove converted version history" }
                log("[History] Converted ${merged.size} stored versions to the blob store")
            }
        }
        if (legacyInitialFile.isFile) {
            val entry = try { readLegacy(legacyInitialFile, list = false).singleOrNull() } catch (e: Exception) {
                log("[History Error] Failed to read initial version: ${e.message}")
                null
            }
            if (entry != null && !initialFile.isFile) writeAtomically(initialFile, entry.toString())
            if (entry != null || initialFile.isFile) check(legacyInitialFile.delete()) { "Could not remove converted initial version" }
        }
    }

    /** Malformed content, as opposed to a failure to read the file at all. */
    private fun isCorruption(e: Exception): Boolean = e is IllegalStateException || e is IllegalArgumentException ||
        e is NumberFormatException || e is java.io.EOFException || e.javaClass.simpleName == "MalformedJsonException"

    /** Reads legacy entries, storing each embedded file as a blob as soon as it is read. */
    private fun readLegacy(file: File, list: Boolean): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        JsonReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
            fun entry(): JSONObject {
                val obj = JSONObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (val key = reader.nextName()) {
                        "files" -> {
                            val files = JSONObject()
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val name = reader.nextName()
                                files.put(name, storeBlob(reader.nextString().toByteArray(StandardCharsets.UTF_8)))
                            }
                            reader.endObject()
                            obj.put("files", files)
                        }
                        "timestamp" -> obj.put(key, reader.nextLong())
                        "id", "formattedTime", "label" -> obj.put(key, reader.nextString())
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                require(obj.has("id") && obj.has("files")) { "Incomplete history entry" }
                return obj
            }
            if (list) {
                if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IllegalStateException("not a list")
                reader.beginArray()
                while (reader.hasNext()) result += entry()
                reader.endArray()
            } else result += entry()
        }
        return result
    }

    private fun writeAtomically(file: File, text: String) = WorkspaceFiles.atomicWrite(file, text.toByteArray(StandardCharsets.UTF_8))
}
