package com.wynh.appapp.bridge

import com.wynh.appapp.workspace.BridgeFileLimits
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Ordered background writes for one workspace, behind `writeFileAsync`. Tasks run one at a time in
 * submission order. Synchronous file calls first [awaitIdle], so a later `readFile` or `writeFile`
 * never overtakes an earlier asynchronous write. Queued text is bounded by [MAX_PENDING_CHARS];
 * beyond it a submission is refused instead of holding more of the heap.
 */
class AsyncWriteQueue private constructor(name: String) {
    private val pendingTasks = AtomicInteger()
    private val pendingChars = AtomicLong()
    @Volatile private var worker: Thread? = null
    private val executor = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "bridge-async-write-$name").apply { isDaemon = true }
    }

    /** Queues [task]; false when the queued text would exceed [MAX_PENDING_CHARS]. */
    fun submit(chars: Long, task: () -> Unit): Boolean {
        if (pendingChars.addAndGet(chars) > MAX_PENDING_CHARS) {
            pendingChars.addAndGet(-chars)
            return false
        }
        pendingTasks.incrementAndGet()
        executor.execute {
            worker = Thread.currentThread()
            try { task() } finally {
                pendingChars.addAndGet(-chars)
                pendingTasks.decrementAndGet()
            }
        }
        return true
    }

    /** Blocks until every write queued so far has finished. A no-op on the queue's own thread. */
    fun awaitIdle() {
        if (pendingTasks.get() == 0 || Thread.currentThread() === worker) return
        executor.submit { }.get()
    }

    companion object {
        /** About one maximum-size text file plus room for small writes. */
        const val MAX_PENDING_CHARS = BridgeFileLimits.MAX_TEXT_BYTES + 4L * 1024 * 1024
        private val queues = ConcurrentHashMap<String, AsyncWriteQueue>()
        fun forWorkspace(root: File): AsyncWriteQueue =
            queues.computeIfAbsent(root.absoluteFile.normalize().path) { AsyncWriteQueue(Integer.toHexString(it.hashCode())) }
    }
}
