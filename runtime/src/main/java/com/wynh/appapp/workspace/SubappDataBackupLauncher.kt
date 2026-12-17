package com.wynh.appapp.workspace

import android.content.Context
import android.net.Uri
import android.os.Bundle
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

/**
 * Activity-owned data-only JSON backup & restore flow shared by App²'s subapp runtime and Chimera.
 * Retains the target subapp across rotation while the system document picker is open.
 */
class SubappDataBackupLauncher(
    private val activity: ComponentActivity,
    private val defaultSeedReader: ((String) -> String?)? = null
) {
    private var targetRecord: SubappRecord? = null
    private var targetUiContext: Context = activity
    private var dialogOpen = false

    private val exportLauncher = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val record = targetRecord
        targetRecord = null
        if (uri != null && record != null) runExport(record, uri)
    }

    private val restoreLauncher = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val record = targetRecord
        targetRecord = null
        if (uri != null && record != null && !activity.isFinishing && !activity.isDestroyed) {
            if (activity.runtimeHost?.ai?.hasRequest(record.id) == true) {
                Toast.makeText(activity, R.string.data_backup_ai_active, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            MaterialAlertDialogBuilder(targetUiContext)
                .setTitle(R.string.data_backup_replace_title)
                .setMessage(R.string.data_backup_replace_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.data_backup_replace_confirm) { _, _ ->
                    if (activity.runtimeHost?.ai?.hasRequest(record.id) == true) {
                        Toast.makeText(activity, R.string.data_backup_ai_active, Toast.LENGTH_LONG).show()
                    } else {
                        runRestore(record, uri)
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

    fun show(record: SubappRecord, uiContext: Context = activity, onClosed: () -> Unit = {}) {
        if (activity.isFinishing || activity.isDestroyed || dialogOpen) return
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

    private fun runExport(record: SubappRecord, uri: Uri) {
        activity.lifecycleScope.launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    val result = SubappDataBackup.exportBytes(record.workspaceDir)
                    val resolver = activity.contentResolver
                    val output = (try { resolver.openOutputStream(uri, "wt") }
                        catch (_: Exception) { null })
                        ?: resolver.openOutputStream(uri, "w")
                        ?: error("Could not open export destination")
                    output.use { stream -> stream.write(result.bytes); stream.flush() }
                    activity.getString(R.string.data_backup_exported)
                }
            } catch (e: IllegalArgumentException) {
                e.message ?: activity.getString(R.string.data_backup_failed)
            } catch (e: IllegalStateException) {
                e.message ?: activity.getString(R.string.data_backup_failed)
            } catch (_: Exception) {
                activity.getString(R.string.data_backup_failed)
            }
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun runRestore(record: SubappRecord, uri: Uri) {
        activity.lifecycleScope.launch {
            var lease: WorkspaceOperations.Lease? = null
            var paused = false
            val message = try {
                val changes = withContext(Dispatchers.IO) {
                    val bytes = readUriBytes(uri)
                    SubappDataBackup.prepareImport(record.workspaceDir, bytes, defaultSeedReader)
                }
                lease = WorkspaceOperations.reserve(record.workspaceDir, replacement = true)
                SubappSessionRegistry.pause(record.id)
                paused = true
                val reserved = lease
                withContext(Dispatchers.IO) {
                    reserved.run {
                        SubappDataBackup.applyPreparedImport(record.workspaceDir, changes)
                    }
                }
                activity.getString(R.string.data_backup_restored)
            } catch (e: IllegalArgumentException) {
                e.message ?: activity.getString(R.string.data_backup_failed)
            } catch (e: IllegalStateException) {
                e.message ?: activity.getString(R.string.data_backup_failed)
            } catch (_: Exception) {
                activity.getString(R.string.data_backup_failed)
            } finally {
                lease?.close()
                if (paused) SubappSessionRegistry.resume(record.id)
            }
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun readUriBytes(uri: Uri): ByteArray {
        val output = ByteArrayOutputStream()
        checkNotNull(activity.contentResolver.openInputStream(uri)).use { input ->
            val buffer = ByteArray(16384)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= SubappDataBackup.MAX_BACKUP_BYTES) { "Backup file is too large." }
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private companion object {
        const val STATE_KEY = "app2.databackup"
    }
}
