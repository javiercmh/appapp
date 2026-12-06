package com.wynh.appapp.bridge

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AsyncWriteQueueTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun runsInSubmissionOrderAndAwaitIdleWaitsForAll() {
        val queue = AsyncWriteQueue.forWorkspace(temporary.newFolder("a"))
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val gate = CountDownLatch(1)
        assertTrue(queue.submit(1) { gate.await(5, TimeUnit.SECONDS); order += 1 })
        for (i in 2..5) assertTrue(queue.submit(1) { order += i })
        Thread { Thread.sleep(100); gate.countDown() }.start()
        queue.awaitIdle()
        assertEquals(listOf(1, 2, 3, 4, 5), order)
    }

    @Test fun refusesTextBeyondThePendingLimitAndRecoversAfterwards() {
        val queue = AsyncWriteQueue.forWorkspace(temporary.newFolder("b"))
        val gate = CountDownLatch(1)
        assertTrue(queue.submit(AsyncWriteQueue.MAX_PENDING_CHARS - 10) { gate.await(5, TimeUnit.SECONDS) })
        assertFalse(queue.submit(11) { fail("refused task must not run") })
        assertTrue(queue.submit(10) { })
        gate.countDown()
        queue.awaitIdle()
        assertTrue(queue.submit(AsyncWriteQueue.MAX_PENDING_CHARS) { })
        queue.awaitIdle()
    }

    @Test fun awaitIdleOnTheQueueThreadDoesNotDeadlock() {
        val queue = AsyncWriteQueue.forWorkspace(temporary.newFolder("c"))
        val done = CountDownLatch(1)
        assertTrue(queue.submit(1) { queue.awaitIdle(); done.countDown() })
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Test fun oneQueuePerWorkspace() {
        val root = temporary.newFolder("d")
        assertSame(AsyncWriteQueue.forWorkspace(root), AsyncWriteQueue.forWorkspace(java.io.File(root.path + "/.")))
        assertNotSame(AsyncWriteQueue.forWorkspace(root), AsyncWriteQueue.forWorkspace(temporary.newFolder("e")))
    }
}
