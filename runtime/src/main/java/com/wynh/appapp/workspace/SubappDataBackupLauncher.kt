package com.wynh.appapp.workspace

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wynh.appapp.SubappSessionRegistry
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.runtime.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** What a bridged backup call ended with; the subapp draws all feedback for it. */
sealed interface DataBackupOutcome {
    data class Saved(val name: String) : DataBackupOutcome
    data object Cancelled : DataBackupOutcome
    /** A restore file passed every check; [token] applies it with [SubappDataBackupLauncher.applyRestore]. */
    data class Chosen(val token: String, val files: Int) : DataBackupOutcome
    data object Restored : DataBackupOutcome
    data class Failed(val code: String, val message: String) : DataBackupOutcome
    /** [SubappDataBackupLauncher.takeRestoreResult] has no restore result to report. */
    data object NoResult : DataBackupOutcome
}

/**
 * Activity-owned data-only JSON backup & restore shared by App²'s subapp runtime and Chimera.
 * [show] draws App²'s own sheet; [exportData], [chooseRestore] and [applyRestore] are the same operations
 * without any host interface, for subapps that draw backup themselves (`hostSettings.exportData()` …).
 * Retains the target subapp across rotation while the system document picker is open; a bridged caller's
 * reply does not survive recreation (its page reloads), so a result arriving afterwards uses the sheet's flow.
 */
class SubappDataBackupLauncher(
    private val activity: ComponentActivity,
    private val defaultSeedReader: ((String) -> String?)? = null
) {
    private var targetRecord: SubappRecord? = null
    private var targetUiContext: Context = activity
    private var dialogOpen = false
    private var exportCallback: ((DataBackupOutcome) -> Unit)? = null
    private var restoreCallback: ((DataBackupOutcome) -> Unit)? = null
    private var working = false
    private var prepared: Prepared? = null

    private class Prepared(val token: String, val recordId: String, val changes: Map<String, String>)

    private val exportLauncher = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val record = targetRecord
        targetRecord = null
        val callback = exportCallback
        exportCallback = null
        when {
            record == null -> callback?.invoke(DataBackupOutcome.Failed("failed", "The backup target was lost."))
            uri == null -> callback?.invoke(DataBackupOutcome.Cancelled)
            callback != null -> runExport(record, uri, callback)
            else -> runExportWithToast(record, uri)
        }
    }

    private val restoreLauncher = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val record = targetRecord
        targetRecord = null
        val callback = restoreCallback
        restoreCallback = null
        if (callback != null) {
            when {
                record == null -> callback(DataBackupOutcome.Failed("failed", "The backup target was lost."))
                uri == null -> callback(DataBackupOutcome.Cancelled)
                else -> prepareRestore(record, uri, callback)
            }
            return@registerForActivityResult
        }
        if (uri != null && record != null && !activity.isFinishing && !activity.isDestroyed) {
            if (aiActive(record)) {
                Toast.makeText(targetUiContext, R.string.data_backup_ai_active, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            MaterialAlertDialogBuilder(targetUiContext)
                .setTitle(R.string.data_backup_replace_title)
                .setMessage(R.string.data_backup_replace_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.data_backup_replace_confirm) { _, _ ->
                    if (aiActive(record)) {
                        Toast.makeText(targetUiContext, R.string.data_backup_ai_active, Toast.LENGTH_LONG).show()
                    } else {
                        activity.lifecycleScope.launch {
                            toast(runCatchingRestore(record, readAndPrepare(record, uri)))
                        }
                    }
                }
                .show()
        }
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply {
                targetRecord?.let {
                    putString("id", it.id)
                    putString("dir", it.directory.absolutePath)
                }
            }
        }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                val saved = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY) ?: return
                val id = saved.getString("id") ?: return
                val dir = saved.getString("dir") ?: return
                targetRecord = SubappRecord(id, File(dir))
            }
        })
    }

    private fun busy(): Boolean = dialogOpen || working || targetRecord != null
    private fun aiActive(record: SubappRecord): Boolean = activity.runtimeHost?.ai?.hasRequest(record.id) == true
    private fun toast(message: String) = Toast.makeText(targetUiContext, message, Toast.LENGTH_LONG).show()

    fun show(record: SubappRecord, uiContext: Context = activity, onClosed: () -> Unit = {}) {
        if (activity.isFinishing || activity.isDestroyed || busy()) return
        dialogOpen = true
        targetUiContext = uiContext
        var launchedPicker = false
        // A bottom sheet: Export is the main action, Restore secondary, then the privacy note and Cancel.
        // The host theme's bottomSheetDialogTheme supplies its surface and shape (App² and Chimera each set one).
        val view = LayoutInflater.from(uiContext).inflate(R.layout.sheet_data_backup, null)
        val dialog = BottomSheetDialog(uiContext).apply {
            setContentView(view)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
        }
        view.findViewById<View>(R.id.data_backup_export).setOnClickListener {
            launchedPicker = true
            targetRecord = record
            dialog.dismiss()
            exportLauncher.launch(SubappDataBackup.suggestedFileName(record.workspaceDir))
        }
        view.findViewById<View>(R.id.data_backup_restore).setOnClickListener {
            launchedPicker = true
            targetRecord = record
            dialog.dismiss()
            restoreLauncher.launch(arrayOf("application/json"))
        }
        view.findViewById<View>(R.id.data_backup_cancel).setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            dialogOpen = false
            if (!launchedPicker && targetRecord?.id == record.id) targetRecord = null
            onClosed()
        }
        dialog.show()
    }

    /** Opens Android's save picker for [record]'s data backup; reports Saved, Cancelled or Failed. */
    fun exportData(record: SubappRecord, uiContext: Context, onResult: (DataBackupOutcome) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return onResult(DataBackupOutcome.Failed("not_visible", "The app is not visible."))
        if (busy()) return onResult(DataBackupOutcome.Failed("busy", "Another backup operation is open."))
        targetUiContext = uiContext
        targetRecord = record
        exportCallback = onResult
        exportLauncher.launch(SubappDataBackup.suggestedFileName(record.workspaceDir))
    }

    /**
     * Opens Android's file picker and checks the chosen backup without changing anything. Reports Chosen with a
     * token for [applyRestore], Cancelled, or Failed with a [SubappDataBackup.BackupFileException] code,
     * `ai_active` or `failed`. A newer choice replaces an earlier unused token.
     */
    fun chooseRestore(record: SubappRecord, uiContext: Context, onResult: (DataBackupOutcome) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return onResult(DataBackupOutcome.Failed("not_visible", "The app is not visible."))
        if (busy()) return onResult(DataBackupOutcome.Failed("busy", "Another backup operation is open."))
        if (aiActive(record)) return onResult(DataBackupOutcome.Failed("ai_active", activity.getString(R.string.data_backup_ai_active)))
        targetUiContext = uiContext
        prepared = null
        targetRecord = record
        restoreCallback = onResult
        restoreLauncher.launch(arrayOf("application/json"))
    }

    /**
     * Replaces [record]'s data files with the backup [token] names. The page reloads once the files are
     * replaced or the attempt failed, usually before [onResult]'s reply can reach it: the reloaded page reads
     * the outcome with [takeRestoreResult].
     */
    fun applyRestore(record: SubappRecord, token: String, onResult: (DataBackupOutcome) -> Unit) {
        val choice = prepared
        if (choice == null || choice.token != token || choice.recordId != record.id) {
            return onResult(DataBackupOutcome.Failed("expired", "Choose the backup file again."))
        }
        if (busy()) return onResult(DataBackupOutcome.Failed("busy", "Another backup operation is open."))
        if (aiActive(record)) return onResult(DataBackupOutcome.Failed("ai_active", activity.getString(R.string.data_backup_ai_active)))
        prepared = null
        working = true
        activity.lifecycleScope.launch {
            val outcome = restore(record, choice.changes)
            working = false
            restoreResults[record.id] = outcome
            onResult(outcome)
        }
    }

    /** The outcome of [record]'s last bridged restore, once: Restored, Failed or NoResult. */
    fun takeRestoreResult(record: SubappRecord): DataBackupOutcome =
        restoreResults.remove(record.id) ?: DataBackupOutcome.NoResult

    private fun prepareRestore(record: SubappRecord, uri: Uri, onResult: (DataBackupOutcome) -> Unit) {
        working = true
        activity.lifecycleScope.launch {
            val outcome = readAndPrepare(record, uri).fold(
                onSuccess = { changes ->
                    val token = java.util.UUID.randomUUID().toString()
                    prepared = Prepared(token, record.id, changes)
                    DataBackupOutcome.Chosen(token, changes.size)
                },
                onFailure = { failure(it) }
            )
            working = false
            onResult(outcome)
        }
    }

    private suspend fun readAndPrepare(record: SubappRecord, uri: Uri): Result<Map<String, String>> =
        withContext(Dispatchers.IO) {
            runCatching { SubappDataBackup.prepareImport(record.workspaceDir, readUriBytes(uri), defaultSeedReader) }
        }

    private fun failure(error: Throwable): DataBackupOutcome.Failed = when (error) {
        is SubappDataBackup.BackupFileException -> DataBackupOutcome.Failed(error.code, error.message.orEmpty())
        is TooLargeException -> DataBackupOutcome.Failed("too_large", error.message.orEmpty())
        is WorkspaceBusyException -> DataBackupOutcome.Failed("busy", error.message.orEmpty())
        else -> DataBackupOutcome.Failed("failed", activity.getString(R.string.data_backup_failed))
    }

    /** The sheet's flow: shows the outcome as a toast. */
    private suspend fun runCatchingRestore(record: SubappRecord, changes: Result<Map<String, String>>): String {
        val outcome = changes.fold(onSuccess = { restore(record, it) }, onFailure = { failure(it) })
        return when (outcome) {
            is DataBackupOutcome.Failed -> outcome.message.ifEmpty { activity.getString(R.string.data_backup_failed) }
            else -> activity.getString(R.string.data_backup_restored)
        }
    }

    private suspend fun restore(record: SubappRecord, changes: Map<String, String>): DataBackupOutcome {
        var lease: WorkspaceOperations.Lease? = null
        var paused = false
        return try {
            lease = try { WorkspaceOperations.reserve(record.workspaceDir, replacement = true) }
                catch (e: IllegalStateException) { throw WorkspaceBusyException(e.message ?: "A workspace operation is in progress") }
            SubappSessionRegistry.pause(record.id)
            paused = true
            val reserved = lease
            withContext(Dispatchers.IO) {
                reserved.run { SubappDataBackup.applyPreparedImport(record.workspaceDir, changes) }
            }
            DataBackupOutcome.Restored
        } catch (e: Exception) {
            failure(e)
        } finally {
            lease?.close()
            if (paused) SubappSessionRegistry.resume(record.id)
        }
    }

    private fun runExport(record: SubappRecord, uri: Uri, onResult: (DataBackupOutcome) -> Unit) {
        working = true
        activity.lifecycleScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    val result = SubappDataBackup.exportBytes(record.workspaceDir)
                    val resolver = activity.contentResolver
                    val output = (try { resolver.openOutputStream(uri, "wt") }
                        catch (_: Exception) { null })
                        ?: resolver.openOutputStream(uri, "w")
                        ?: error("Could not open export destination")
                    output.use { stream -> stream.write(result.bytes); stream.flush() }
                    DataBackupOutcome.Saved(displayName(uri) ?: result.fileName)
                }
            } catch (e: IllegalArgumentException) {
                DataBackupOutcome.Failed("failed", e.message ?: activity.getString(R.string.data_backup_failed))
            } catch (_: Exception) {
                DataBackupOutcome.Failed("write_failed", activity.getString(R.string.data_backup_failed))
            }
            working = false
            onResult(outcome)
        }
    }

    /** The name the picker gave the file, which can differ from the suggestion ("… (1).json"). */
    private fun displayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    /** The sheet's flow: a toast for each outcome. */
    private fun runExportWithToast(record: SubappRecord, uri: Uri) =
        runExport(record, uri) { outcome ->
            toast(
                when (outcome) {
                    is DataBackupOutcome.Failed -> outcome.message
                    else -> activity.getString(R.string.data_backup_exported)
                }
            )
        }

    private class TooLargeException(message: String) : IllegalArgumentException(message)
    private class WorkspaceBusyException(message: String) : IllegalStateException(message)

    private fun readUriBytes(uri: Uri): ByteArray {
        val output = ByteArrayOutputStream()
        checkNotNull(activity.contentResolver.openInputStream(uri)).use { input ->
            val buffer = ByteArray(16384)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > SubappDataBackup.MAX_BACKUP_BYTES) throw TooLargeException("Backup file is too large.")
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private companion object {
        const val STATE_KEY = "app2.databackup"
        /** Process-wide, so a result survives the page reload and activity recreation (main thread only). */
        val restoreResults = mutableMapOf<String, DataBackupOutcome>()
    }
}
