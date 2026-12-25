package com.wynh.chimera

import com.wynh.appapp.workspace.WorkspaceFiles
import java.io.File

/**
 * When the commit of the last in-place content update was made. A new APK whose bundle is the same
 * version but an older commit then leaves the newer content in place.
 */
internal object ContentUpdateRecord {
    private fun file(appDir: File) = File(appDir, "content-update")

    fun write(appDir: File, commit: String, time: Long) =
        WorkspaceFiles.atomicWrite(file(appDir), "$commit $time".toByteArray(Charsets.UTF_8))

    /** Null unless the record is about [commit]. */
    fun time(appDir: File, commit: String): Long? = runCatching {
        val (recorded, time) = file(appDir).readText().split(" ")
        time.toLong().takeIf { recorded == commit }
    }.getOrNull()
}
