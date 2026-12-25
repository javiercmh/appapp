package com.wynh.chimera

import android.os.Handler
import android.os.Looper
import com.wynh.appapp.SubappSessionRegistry
import java.util.concurrent.CountDownLatch

/**
 * [ChimeraUpdates.applyContent] with the page suspended while its files are replaced and reloaded afterwards,
 * as App² does: a page loaded before the replacement still runs the old code and can no longer save.
 * Blocking; call from a background thread.
 */
internal fun ChimeraUpdates.applyContentAndReload(
    update: ChimeraUpdates.ContentUpdate,
    expectedCommit: String? = null,
    acceptedChange: ChimeraUpdates.PublisherChange? = null,
    staged: ChimeraUpdates.StagedContent? = null,
    progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    installing: () -> Unit = {},
    installed: () -> Unit = {},
) {
    val main = Handler(Looper.getMainLooper())
    var paused = false
    try {
        applyContent(update, expectedCommit, acceptedChange, staged, progress, installing = {
            installing()
            val suspended = CountDownLatch(1)
            main.post { SubappSessionRegistry.pause(appId); suspended.countDown() }
            suspended.await()
            paused = true
        }, installed = installed)
    } finally {
        if (paused) main.post { SubappSessionRegistry.resume(appId) }
    }
}
