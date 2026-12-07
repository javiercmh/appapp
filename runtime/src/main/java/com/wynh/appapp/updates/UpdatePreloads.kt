package com.wynh.appapp.updates

import android.content.Context
import com.wynh.appapp.host.HostCompatibility
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Package files of updates a check found, downloaded ahead so that accepting one needs no network.
 * Only a complete package is kept, one per app, outside the workspace and the evictable cache.
 * Nothing here is installed without the user accepting the update.
 */
class UpdatePreloads internal constructor(private val root: File) {
    private fun folder(id: String) = File(root, id)

    /** The complete package of [commit], or null. */
    fun find(id: String, commit: String): File? = File(folder(id), commit).takeIf { File(it, "manifest.json").isFile }

    fun clear(id: String) { folder(id).deleteRecursively() }

    /** Downloads what [details] describes; files the app already has are copied. A failure leaves nothing. */
    fun load(record: SubappRecord, details: UpdateDetails, downloader: GitHubUpdateDownloader) {
        if (find(record.id, details.commit) != null) return
        val updater = WorkspaceUpdater(record.directory)
        val reusable = synchronized(WorkspaceLocks.forWorkspace(record.workspaceDir)) { updater.plan(details) }?.reusable ?: return
        val download = downloader.download(details.source, HostCompatibility.LEVEL.toLong(), details.commit,
            reuse = { path, target -> reusable[path]?.let { updater.copyIfUnchanged(path, it, target) } ?: false })
        try {
            // The app may have been deleted meanwhile.
            if (download.pkg != details.pkg || !record.workspaceDir.isDirectory) return
            clear(record.id)
            check(folder(record.id).mkdirs())
            download.directory.renameTo(File(folder(record.id), details.commit))
        } finally { download.directory.deleteRecursively() }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val mutex = Mutex()

        fun of(context: Context) = UpdatePreloads(File(context.noBackupFilesDir, "update-preloads"))

        /** Loads in the background, one app at a time; the install downloads whatever this did not. */
        fun start(context: Context, record: SubappRecord, details: UpdateDetails?): Job? {
            val app = context.applicationContext
            if (details == null) return null
            return scope.launch { mutex.withLock { runCatching { of(app).load(record, details, GitHubUpdateDownloader(app.cacheDir)) } } }
        }
    }
}
