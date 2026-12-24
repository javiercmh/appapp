package com.wynh.appapp.bridge

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wynh.appapp.workspace.SubappMetadataLoader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** A subapp's notifications carry its identity, and scheduling does not depend on exact-alarm access. */
@RunWith(AndroidJUnit4::class)
class SubappNotificationDeviceTest {
    private val summaryId = Int.MIN_VALUE
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun posted(tag: String): Notification {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 7 }?.let { return it.notification }
            assertTrue("Timed out", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(100)
        }
    }

    private fun png(file: File, transparent: Boolean) {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (!transparent) canvas.drawColor(Color.BLUE)
        canvas.drawCircle(48f, 48f, 32f, Paint().apply { color = Color.WHITE })
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun withSubapp(glyphIsTransparent: Boolean, block: (String, NativeStorageBridge) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val id = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "subapps/$id")
        val workspace = File(directory, "workspace").apply { check(mkdirs()) }
        try {
            png(File(workspace, "icon.png"), transparent = false)
            png(File(workspace, "glyph.png"), transparent = glyphIsTransparent)
            File(workspace, "manifest.json").writeText(
                """{"name":"Notification Test","icons":[{"src":"glyph.png","purpose":"monochrome"},{"src":"icon.png"}]}"""
            )
            block(id, NativeStorageBridge(context, id, workspace))
        } finally {
            NativeStorageBridge.cancelAllForSubapp(context, id)
            directory.deleteRecursively()
        }
    }

    @Test fun carriesTheSubappsNameAndIcons() = withSubapp(glyphIsTransparent = true) { id, bridge ->
        assertTrue(bridge.showNotificationWithId(7, "Title", "Message"))
        val notification = posted(id)
        assertEquals("Notification Test", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertNotNull(notification.getLargeIcon())
        assertEquals(Icon.TYPE_BITMAP, notification.smallIcon.type)
    }

    @Test fun isGroupedPerSubappAndTheSummaryLeavesWithTheLastOne() = withSubapp(glyphIsTransparent = true) { id, bridge ->
        fun ids() = manager.activeNotifications.filter { it.tag == id }.map { it.id }.toSet()
        fun await(expected: Set<Int>) {
            val end = SystemClock.uptimeMillis() + 10_000
            while (ids() != expected) {
                assertTrue("Expected $expected, was ${ids()}", SystemClock.uptimeMillis() < end)
                SystemClock.sleep(100)
            }
        }
        assertTrue(bridge.showNotificationWithId(7, "One", "Message"))
        assertTrue(bridge.showNotificationWithId(8, "Two", "Message"))
        await(setOf(7, 8, summaryId))
        assertEquals(1, manager.activeNotifications.filter { it.tag == id }.map { it.notification.group }.toSet().size)
        bridge.cancelNotification(7)
        await(setOf(8, summaryId))
        bridge.cancelNotification(8)
        await(emptySet())
    }

    @Test fun anOpaqueGlyphIsReplacedByTheHostsBell() = withSubapp(glyphIsTransparent = false) { id, bridge ->
        assertTrue(bridge.showNotificationWithId(7, "Title", "Message"))
        assertEquals(Icon.TYPE_RESOURCE, posted(id).smallIcon.type)
    }

    @Test fun aMonochromeGlyphIsNeverTheAppIcon() {
        val manifest = JSONObject(
            """{"icons":[{"src":"glyph.png","purpose":"monochrome"},{"src":"icon.png","purpose":"any monochrome"}]}"""
        )
        assertEquals("icon.png", SubappMetadataLoader.primaryIconPath(manifest))
        assertEquals("glyph.png", SubappMetadataLoader.monochromeIconPath(manifest))
        assertNull(SubappMetadataLoader.monochromeIconPath(JSONObject("""{"icons":[{"src":"icon.png"}]}""")))
    }

    @Test fun changingTheAppIconKeepsTheStatusBarGlyph() = withSubapp(glyphIsTransparent = true) { id, _ ->
        val record = com.wynh.appapp.workspace.SubappRecord(id, File(context.filesDir, "subapps/$id"))
        val identity = com.wynh.appapp.workspace.AppIdentityManager(context, record)
        val png = File(record.workspaceDir, "icon.png").readBytes()
        val changes = listOf(
            com.wynh.appapp.workspace.AppIdentityManager.IconChange.Replace(png),
            com.wynh.appapp.workspace.AppIdentityManager.IconChange.Reset,
        )
        for (change in changes) {
            assertTrue(identity.save("Notification Test", "", change))
            val manifest = JSONObject(File(record.workspaceDir, "manifest.json").readText())
            assertEquals("glyph.png", SubappMetadataLoader.monochromeIconPath(manifest))
        }
    }

    /** Run with exact-alarm access both allowed and denied: neither may refuse the reminder. */
    @Test fun schedulesWithOrWithoutExactAlarmAccess() = withSubapp(glyphIsTransparent = true) { id, bridge ->
        assertTrue(bridge.canScheduleInexactNotifications())
        assertTrue(bridge.scheduleNotification(9, (System.currentTimeMillis() + 3_600_000).toString(), "Title", "Message"))
        assertTrue(NativeStorageBridge.hasPersistedAlarms(context, id))
        bridge.cancelScheduledNotification(9)
        assertFalse(NativeStorageBridge.hasPersistedAlarms(context, id))
    }
}
