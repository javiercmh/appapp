package com.wynh.appapp.bridge

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimerNotificationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun posted(tag: String): Notification? =
        manager.activeNotifications.firstOrNull { it.tag == tag }?.notification

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            assertTrue("Timed out", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(100)
        }
    }

    @Test fun stopActionRecordsTheTimeAndRemovesTheNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val id = "timer-notification-test"
        try {
            val bridge = NativeStorageBridge(context, id, java.io.File(context.cacheDir, id))
            val since = System.currentTimeMillis() - 90_000
            assertTrue(bridge.showTimerNotification(7, since.toString(), "", "Break", "Stop"))
            await { posted(id) != null }
            val notification = posted(id)!!
            assertEquals(since, notification.`when`)
            assertTrue(notification.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertEquals("", bridge.takeTimerStop(7))

            val before = System.currentTimeMillis()
            notification.actions.single().actionIntent.send()
            await { posted(id) == null }
            assertTrue(bridge.takeTimerStop(7).toLong() >= before)
            assertEquals("", bridge.takeTimerStop(7))
        } finally {
            NativeStorageBridge.cancelAllForSubapp(context, id)
        }
    }
}
