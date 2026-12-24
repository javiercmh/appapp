package com.wynh.appapp.bridge

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.wynh.appapp.host.runtimeHost
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.wynh.appapp.workspace.BridgeWorkspaceFiles
import com.wynh.appapp.workspace.SubappRepository

/**
 * Native side of `window.AndroidStorage`, `window.AndroidMemory` and `window.AndroidNotification`.
 * It is never registered with `addJavascriptInterface` directly: only [jsMethods] are reachable,
 * through the token-gated dispatcher that `SubappWebViews` exposes to the subapp origin.
 * Provides persistent state storage, unified workspace file system access (read/write/delete/list),
 * storage telemetry, and native system notifications.
 */
class NativeStorageBridge(
    private val context: Context,
    private val subappId: String,
    private val appWorkspaceDir: File,
    private val onLogListener: ((String) -> Unit)? = null,
    private val onRequestNotificationPermission: (() -> Unit)? = null,
    private val onSetSelectionMenuSuppressed: ((Boolean) -> Unit)? = null
) {
    @Volatile private var workspaceVersion = com.wynh.appapp.workspace.WorkspaceOperations.version(appWorkspaceDir)
    private fun workspaceUnavailable(): Boolean = com.wynh.appapp.workspace.WorkspaceOperations.isBusy(appWorkspaceDir) ||
        workspaceVersion != com.wynh.appapp.workspace.WorkspaceOperations.version(appWorkspaceDir)

    private val sharedPrefs: SharedPreferences =
        context.getSharedPreferences("runtime_app_state_$subappId", Context.MODE_PRIVATE)

    private val workspaceDir: File
        get() {
            val dir = appWorkspaceDir
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

    private fun log(message: String) {
        onLogListener?.invoke(message)
    }

    /** The complete JavaScript surface, with the parameter types the dispatcher validates. */
    val jsMethods: Map<String, BridgeMethod> by lazy {
        val s = ArgType.STRING
        val i = ArgType.INT
        mapOf(
            "saveState" to BridgeMethod(s, s) { saveState(it[0] as String, it[1] as String) },
            "loadState" to BridgeMethod(s, s) { loadState(it[0] as String, it[1] as String) },
            "removeState" to BridgeMethod(s) { removeState(it[0] as String) },
            "clearAllState" to BridgeMethod { clearAllState() },
            "writeFile" to BridgeMethod(s, s) { writeFile(it[0] as String, it[1] as String) },
            AWAIT_ASYNC_WRITES to BridgeMethod(s, i) { awaitAsyncReceived(it[0] as String, it[1] as Int); true },
            TokenGatedBridge.DOCUMENT_GENERATION to BridgeMethod(ArgType.BOOLEAN) { documentStarted(it[0] as Boolean) },
            "readFile" to BridgeMethod(s) { readFile(it[0] as String) },
            "appendFile" to BridgeMethod(s, s, i) { appendFile(it[0] as String, it[1] as String, it[2] as Int) },
            "writeFileBase64" to BridgeMethod(s, s) { writeFileBase64(it[0] as String, it[1] as String) },
            "readFileBase64" to BridgeMethod(s) { readFileBase64(it[0] as String) },
            "fileExists" to BridgeMethod(s) { fileExists(it[0] as String) },
            "deleteFile" to BridgeMethod(s) { deleteFile(it[0] as String) },
            "listFiles" to BridgeMethod { listFiles() },
            "getStorageStats" to BridgeMethod { getStorageStats() },
            "getWorkspaceFiles" to BridgeMethod { getWorkspaceFiles() },
            "readWorkspaceFile" to BridgeMethod(s) { readWorkspaceFile(it[0] as String) },
            "writeWorkspaceFile" to BridgeMethod(s, s) { writeWorkspaceFile(it[0] as String, it[1] as String) },
            "workspaceFileExists" to BridgeMethod(s) { workspaceFileExists(it[0] as String) },
            "hasNotificationPermission" to BridgeMethod { hasNotificationPermission() },
            "requestNotificationPermission" to BridgeMethod { requestNotificationPermission() },
            "setSelectionMenuSuppressed" to BridgeMethod(ArgType.BOOLEAN) { setSelectionMenuSuppressed(it[0] as Boolean) },
            "readClipboardText" to BridgeMethod { readClipboardText() },
            "openNotificationSettings" to BridgeMethod { openNotificationSettings() },
            "showTimerNotification" to BridgeMethod(i, s, s, s, s) {
                showTimerNotification(it[0] as Int, it[1] as String, it[2] as String, it[3] as String, it[4] as String)
            },
            "takeTimerStop" to BridgeMethod(i) { takeTimerStop(it[0] as Int) },
            "showNotification" to BridgeMethod(s, s) { showNotification(it[0] as String, it[1] as String) },
            "showNotificationWithId" to BridgeMethod(i, s, s) { showNotificationWithId(it[0] as Int, it[1] as String, it[2] as String) },
            "scheduleNotification" to BridgeMethod(i, s, s, s) {
                scheduleNotification(it[0] as Int, it[1] as String, it[2] as String, it[3] as String)
            },
            "cancelScheduledNotification" to BridgeMethod(i) { cancelScheduledNotification(it[0] as Int) },
            "canScheduleInexactNotifications" to BridgeMethod { canScheduleInexactNotifications() },
            "canScheduleExactNotifications" to BridgeMethod { canScheduleExactNotifications() },
            "requestExactNotificationPermission" to BridgeMethod { requestExactNotificationPermission() },
            "openExactAlarmSettings" to BridgeMethod { openExactAlarmSettings() },
            "cancelNotification" to BridgeMethod(i) { cancelNotification(it[0] as Int) }
        )
    }

    // --- Persistent Key-Value State Access ---

    fun saveState(key: String, value: String): Boolean {
        return try {
            sharedPrefs.edit().putString(key, value).apply()
            log("[Storage] Saved state key '$key' (${value.length} chars)")
            true
        } catch (e: Exception) {
            log("[Storage Error] Failed to save key '$key': ${e.message}")
            false
        }
    }

    fun loadState(key: String, defaultValue: String = ""): String {
        return try {
            val result = sharedPrefs.getString(key, defaultValue) ?: defaultValue
            log("[Storage] Loaded state key '$key' (${result.length} chars)")
            result
        } catch (e: Exception) {
            log("[Storage Error] Failed to load key '$key': ${e.message}")
            defaultValue
        }
    }

    fun removeState(key: String): Boolean {
        sharedPrefs.edit().remove(key).apply()
        log("[Storage] Removed state key '$key'")
        return true
    }

    fun clearAllState(): Boolean {
        sharedPrefs.edit().clear().apply()
        log("[Storage] Cleared all key-value state")
        return true
    }

    // --- Unified File System Access (Stored directly in workspace/) ---

    private fun bridgeFiles() = BridgeWorkspaceFiles(workspaceDir, ::log)

    private val asyncWrites = AsyncWriteQueue.forWorkspace(appWorkspaceDir)

    /** Highest `writeFileAsync` sequence number received per document, for [awaitAsyncReceived]. */
    private val asyncReceived = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 32
    }
    private val asyncReceivedLock = Object()

    /**
     * Queues one `writeFileAsync` body that arrived through [AsyncFileChannel]: UTF-8 bytes from
     * [offset] to the end of [frame]. [done] receives the outcome on the queue's thread. A write
     * refused before queueing (stale page, too much text queued) reports false at once. [generation]
     * is the workspace generation the sending document started with: unlike a synchronous call, a
     * message can outlive its page, so the bridge's current generation does not identify it.
     */
    fun writeUtf8Async(document: String, generation: String, sequence: Int, fileName: String, frame: ByteArray, offset: Int, done: (Boolean) -> Unit) {
        try {
            fun stale() = generation != com.wynh.appapp.workspace.WorkspaceOperations.version(appWorkspaceDir).toString()
            if (workspaceUnavailable() || stale()) { done(false); return }
            val queued = asyncWrites.submit((frame.size - offset).toLong()) {
                done(runCatching { writeUtf8Now(fileName, frame.copyOfRange(offset, frame.size), ::stale) }.getOrDefault(false))
            }
            if (!queued) {
                log("[Storage Error] Refused asynchronous write of '${com.wynh.appapp.workspace.WorkspaceFiles.printable(fileName)}': earlier asynchronous writes are still pending")
                done(false)
            }
        } finally {
            synchronized(asyncReceivedLock) {
                if ((asyncReceived[document] ?: 0) < sequence) asyncReceived[document] = sequence
                asyncReceivedLock.notifyAll()
            }
        }
    }

    /**
     * Called by the shim before a synchronous file call while its document has `writeFileAsync`
     * calls in flight: waits until message [sequence] has been received and queued, so the
     * synchronous call (which then waits for the queue) cannot overtake it. Bounded by a timeout
     * because the message travels on another channel.
     */
    fun awaitAsyncReceived(document: String, sequence: Int) {
        val deadline = System.nanoTime() + ASYNC_RECEIVE_TIMEOUT_NANOS
        synchronized(asyncReceivedLock) {
            while ((asyncReceived[document] ?: 0) < sequence) {
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                if (remaining <= 0) {
                    // Never wait for the same lost message twice.
                    asyncReceived[document] = sequence
                    log("[Storage Warning] An asynchronous write did not arrive in time; continuing")
                    return
                }
                asyncReceivedLock.wait(remaining)
            }
        }
    }

    private fun writeUtf8Now(fileName: String, bytes: ByteArray, stale: () -> Boolean): Boolean {
        if (workspaceUnavailable() || stale()) return false
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable() || stale()) return@synchronized false
            try {
                bridgeFiles().writeUtf8(fileName, bytes)
            } catch (e: Exception) {
                log("[Storage Error] Failed to write file: ${e.message}")
                false
            }
        }
    }

    fun writeFile(fileName: String, content: String): Boolean {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return false
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized false
            try {
                bridgeFiles().writeText(fileName, content)
            } catch (e: Exception) {
                log("[Storage Error] Failed to write file: ${e.message}")
                false
            }
        }
    }

    /** Appends whole lines to a bounded event-log file; see [BridgeWorkspaceFiles.appendText]. */
    fun appendFile(fileName: String, content: String, maxBytes: Int): Boolean {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return false
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized false
            try {
                bridgeFiles().appendText(fileName, content, maxBytes.toLong())
            } catch (e: Exception) {
                log("[Storage Error] Failed to append to file: ${e.message}")
                false
            }
        }
    }

    fun readFile(fileName: String): String {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return ""
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized ""
            try {
                bridgeFiles().readText(fileName)
            } catch (e: Exception) {
                log("[Storage Error] Failed to read file: ${e.message}")
                ""
            }
        }
    }

    /**
     * Writes binary content (image, font, any non-text asset) to a workspace file.
     * Accepts either a bare base64 payload or a full `data:<mime>;base64,...` URL as produced by
     * `FileReader.readAsDataURL()` / `canvas.toDataURL()`.
     *
     * Once written, the file is served by this subapp's local origin, so a web app can
     * simply reference it: `<img src="assets/photo_123.jpg">`.
     */
    fun writeFileBase64(fileName: String, base64: String): Boolean {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return false
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized false
            try {
                bridgeFiles().writeBase64(fileName, base64)
            } catch (e: Exception) {
                log("[Storage Error] Failed to write binary file: ${e.message}")
                false
            }
        }
    }

    /**
     * Reads a workspace file back as a base64 string. Returns "" if missing or over the size cap.
     * Encoded without line wrapping so the result is safe to hand to `atob()` or embed in a `data:` URL.
     */
    fun readFileBase64(fileName: String): String {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return ""
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized ""
            try {
                bridgeFiles().readBase64(fileName)
            } catch (e: Exception) {
                log("[Storage Error] Failed to read binary file: ${e.message}")
                ""
            }
        }
    }

    fun fileExists(fileName: String): Boolean {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return false
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized false
            try {
                bridgeFiles().exists(fileName)
            } catch (_: Exception) {
                false
            }
        }
    }

    fun deleteFile(fileName: String): Boolean {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return false
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized false
            try {
                bridgeFiles().delete(fileName)
            } catch (e: Exception) {
                log("[Storage Error] Failed to delete file: ${e.message}")
                false
            }
        }
    }

    fun listFiles(): String {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return "[]"
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized "[]"
            try {
                val jsonArray = JSONArray()
                for (entry in bridgeFiles().list()) {
                    jsonArray.put(JSONObject().apply {
                        put("name", entry.name)
                        put("size", entry.size)
                        put("lastModified", entry.lastModified)
                    })
                }
                jsonArray.toString()
            } catch (e: Exception) {
                log("[Storage Error] Failed to list files: ${e.message}")
                "[]"
            }
        }
    }

    // --- Storage & System Telemetry ---

    fun getStorageStats(): String {
        asyncWrites.awaitIdle()
        if (workspaceUnavailable()) return "{}"
        return synchronized(com.wynh.appapp.updates.WorkspaceLocks.forWorkspace(appWorkspaceDir)) {
            if (workspaceUnavailable()) return@synchronized "{}"
            val filesDir = context.filesDir
            val freeSpace = filesDir.freeSpace
            val totalSpace = filesDir.totalSpace
            val usableSpace = filesDir.usableSpace

            var appFilesBytes = 0L
            var appFilesCount = 0
            if (workspaceDir.exists()) {
                for (f in com.wynh.appapp.workspace.WorkspaceFiles.regularFiles(workspaceDir)) {
                    appFilesBytes += f.length()
                    appFilesCount++
                }
            }

            val json = JSONObject().apply {
                put("freeSpaceBytes", freeSpace)
                put("totalSpaceBytes", totalSpace)
                put("usableSpaceBytes", usableSpace)
                put("appFilesCount", appFilesCount)
                put("appFilesBytes", appFilesBytes)
                put("filesDir", workspaceDir.absolutePath)
            }
            return json.toString()
        }
    }

    // --- Workspace Project Access Aliases ---

    fun getWorkspaceFiles(): String = listFiles()

    fun readWorkspaceFile(fileName: String): String = readFile(fileName)

    fun writeWorkspaceFile(fileName: String, content: String): Boolean = writeFile(fileName, content)

    fun workspaceFileExists(fileName: String): Boolean = fileExists(fileName)

    // --- Native Notifications Bridge ---

    fun hasNotificationPermission(): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun requestNotificationPermission(): Boolean {
        if (hasNotificationPermission()) return true
        onRequestNotificationPermission?.invoke()
        return false
    }

    /**
     * The start script of a new document reports here before any page script runs. [pageStarted]
     * alone is too late: onPageStarted arrives on the UI thread, so a page reloaded after a
     * replacement could first read every file as empty and then be allowed to write. Only the top
     * frame binds, because an outdated page could open a frame of its own origin, and not while an
     * operation holds the workspace, because the page reloads when that ends.
     */
    private fun documentStarted(topFrame: Boolean): String {
        val operations = com.wynh.appapp.workspace.WorkspaceOperations
        val version = operations.version(appWorkspaceDir)
        if (topFrame && !operations.isBusy(appWorkspaceDir)) workspaceVersion = version
        return version.toString()
    }

    /** Call from the WebView's onPageStarted. */
    fun pageStarted() {
        workspaceVersion = com.wynh.appapp.workspace.WorkspaceOperations.version(appWorkspaceDir)
    }

    /**
     * The clipboard's plain text, for a subapp's paste button: WebView refuses
     * `navigator.clipboard.readText()`. Android 10+ gives it only to the focused app, and Android 12+
     * may tell the user about the read. Only the clip's own text is read, never a URI it points to.
     */
    fun readClipboardText(): String = try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardReply(clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text)
    } catch (e: Exception) {
        onLogListener?.invoke("[Clipboard Error] ${e.message}")
        CLIPBOARD_UNAVAILABLE
    }

    /**
     * Hides or restores Android's floating text-selection menu for the current page load.
     * Selection handles and selection events keep working; the subapp supplies its own actions.
     */
    fun setSelectionMenuSuppressed(suppressed: Boolean): Boolean {
        val callback = onSetSelectionMenuSuppressed ?: return false
        return try {
            callback(suppressed)
            true
        } catch (e: Exception) {
            onLogListener?.invoke("[Selection Menu Error] ${e.message}")
            false
        }
    }

    /**
     * Opens this app's notification settings screen. The only way back for a user who denied the
     * runtime prompt twice (Android then refuses to show it again) or who is on API 26-32, where
     * there is no runtime prompt at all but notifications can still be switched off.
     */
    fun openNotificationSettings(): Boolean {
        val screens = listOf(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
        )
        screens.forEach { intent ->
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: Exception) {
                // Try the next screen.
            }
        }
        log("[Permissions Error] Could not open notification settings.")
        return false
    }

    fun showNotification(title: String, message: String): Boolean {
        val notificationId = (System.currentTimeMillis() % 100000).toInt()
        return showNotificationWithId(notificationId, title, message)
    }

    fun showNotificationWithId(id: Int, title: String, message: String): Boolean {
        return try {
            if (!hasNotificationPermission()) {
                log("[Notification Warning] Cannot post notification: permission not granted.")
                onRequestNotificationPermission?.invoke()
                return false
            }

            val intent = checkNotNull(context.runtimeHost) { "No runtime host" }.subappIntent(context, subappId)
            val pendingIntent = PendingIntent.getActivity(
                    context,
                    scopedId(subappId, id),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .apply {
                    SubappNotificationStyle.apply(context, this, subappId)
                    if (pendingIntent != null) {
                        setContentIntent(pendingIntent)
                    }
                }
                .build()

            SubappNotificationStyle.post(context, subappId, id, notification, intent)
            rememberNotification(context, subappId, id)
            log("[Notification] Posted notification #$id: '$title' - '$message'")
            true
        } catch (e: SecurityException) {
            log("[Notification Error] Permission denied: ${e.message}")
            false
        } catch (e: Exception) {
            log("[Notification Error] Failed to show notification: ${e.message}")
            false
        }
    }

    /**
     * Posts an ongoing notification whose clock counts up from [sinceMillis], with one action
     * labelled [stopLabel] that stops it without opening the app (see [takeTimerStop]). Re-using an
     * [id] updates it. Android removes it at [untilMillis]; pass "" to leave it until stopped.
     * Times are epoch milliseconds, passed as strings like in [scheduleNotification].
     */
    fun showTimerNotification(id: Int, sinceMillis: String, untilMillis: String, title: String, stopLabel: String): Boolean {
        return try {
            val since = sinceMillis.toDoubleOrNull()?.toLong() ?: return false
            val timeout = untilMillis.toDoubleOrNull()?.toLong()?.let { it - System.currentTimeMillis() }
            if (timeout != null && timeout <= 0) return false
            if (!hasNotificationPermission()) {
                log("[Notification Warning] Cannot post timer: permission not granted.")
                onRequestNotificationPermission?.invoke()
                return false
            }
            ensureNotificationChannel(context)
            takeTimerStop(id) // A stop recorded for an earlier run does not apply to this one.

            val open = checkNotNull(context.runtimeHost) { "No runtime host" }.subappIntent(context, subappId)
            val content = PendingIntent.getActivity(
                context, scopedId(subappId, id), open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val stop = PendingIntent.getBroadcast(
                context, scopedId(subappId, id),
                Intent(context, TimerNotificationReceiver::class.java)
                    .setData(Uri.parse("appapp-timer://subapp/$subappId/$id"))
                    .putExtra(TimerNotificationReceiver.EXTRA_SUBAPP_ID, subappId)
                    .putExtra(TimerNotificationReceiver.EXTRA_ID, id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setWhen(since)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setOngoing(true)
                .setSilent(true)
                .apply {
                    SubappNotificationStyle.apply(context, this, subappId)
                    if (content != null) setContentIntent(content)
                    if (timeout != null) setTimeoutAfter(timeout)
                }
                .addAction(android.R.drawable.ic_media_pause, stopLabel, stop)
                .build()

            NotificationManagerCompat.from(context).notify(subappId, id, notification)
            rememberNotification(context, subappId, id)
            true
        } catch (e: SecurityException) {
            log("[Notification Error] Permission denied: ${e.message}")
            false
        } catch (e: Exception) {
            log("[Notification Error] Failed to show timer: ${e.message}")
            false
        }
    }

    /** When the user tapped Stop on timer [id], in epoch milliseconds, or "". Reading it clears it. */
    fun takeTimerStop(id: Int): String {
        val prefs = notificationPreferences(context, subappId)
        val at = prefs.getLong("stop_$id", 0L)
        if (at == 0L) return ""
        prefs.edit().remove("stop_$id").apply()
        return at.toString()
    }

    /**
     * Schedules a notification to be posted at [triggerAtMillis] (epoch milliseconds, passed as a
     * string because JS numbers cross the bridge as doubles). Re-using an [id] replaces the
     * previously scheduled alarm, which is what makes rescheduling idempotent for the caller.
     * Fires even when the app is closed; survives reboot via the persisted alarm list.
     */
    fun scheduleNotification(id: Int, triggerAtMillis: String, title: String, message: String): Boolean {
        val at = triggerAtMillis.toDoubleOrNull()?.toLong()
        if (at == null || at <= System.currentTimeMillis()) {
            log("[Notification Warning] Ignored schedule #$id: trigger time is missing or in the past.")
            return false
        }
        if (!hasNotificationPermission()) return false
        val scheduled = scheduleAlarm(context, subappId, id, at, title, message)
        log(
            if (scheduled) "[Notification] Scheduled #$id for $at: '$title'"
            else "[Notification Error] Could not schedule #$id"
        )
        return scheduled
    }

    fun cancelScheduledNotification(id: Int): Boolean {
        cancelAlarm(context, subappId, id)
        log("[Notification] Cancelled scheduled notification #$id")
        return true
    }

    /** Tells pages that scheduling works without exact-alarm access (host level 17). */
    fun canScheduleInexactNotifications(): Boolean = true

    /** Whether the app can schedule precise reminders right now. */
    fun canScheduleExactNotifications(): Boolean = canScheduleExact(context)

    /** Opens Android's user-controlled Alarms & reminders access screen. */
    fun requestExactNotificationPermission(): Boolean = openExactAlarmSettings()

    fun openExactAlarmSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || canScheduleExact(context)) return true
        if (!declaresExactAlarmAccess(context)) return false
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
            .setData(Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            log("[Permissions Error] Could not open Alarms & reminders settings: ${e.message}")
            false
        }
    }

    fun cancelNotification(id: Int): Boolean {
        return try {
            NotificationManagerCompat.from(context).cancel(subappId, id)
            SubappNotificationStyle.removeEmptyGroup(context, subappId, id)
            forgetNotification(context, subappId, id)
            log("[Notification] Cancelled notification #$id")
            true
        } catch (e: Exception) {
            log("[Notification Error] Failed to cancel notification #$id: ${e.message}")
            false
        }
    }

    companion object {
        /** Internal method the shim calls before synchronous file calls; not part of the public objects. */
        const val AWAIT_ASYNC_WRITES = "__awaitAsyncWrites"

        /** Longest clipboard text handed to a page, in characters. */
        const val MAX_CLIPBOARD_CHARS = 1_000_000
        private const val CLIPBOARD_UNAVAILABLE = """{"error":"unavailable"}"""

        /** The `readClipboardText` reply: `{"text": …}` (empty when there is none) or `{"error":"too_large"}`. */
        fun clipboardReply(text: CharSequence?): String =
            if ((text?.length ?: 0) > MAX_CLIPBOARD_CHARS) """{"error":"too_large"}"""
            else com.google.gson.JsonObject().apply { addProperty("text", text?.toString().orEmpty()) }.toString()
        private const val ASYNC_RECEIVE_TIMEOUT_NANOS = 10_000_000_000L

        /** Methods that touch workspace files; the shim orders them after pending asynchronous writes. */
        val FILE_METHODS = setOf(
            "writeFile", "readFile", "appendFile", "writeFileBase64", "readFileBase64", "fileExists", "deleteFile",
            "listFiles", "getStorageStats", "getWorkspaceFiles", "readWorkspaceFile", "writeWorkspaceFile", "workspaceFileExists"
        )

        /** True for error and warning lines (`[Storage Error] …`), which belong in `app.log`. */
        fun isProblemLine(line: String): Boolean {
            val tag = line.substringBefore(']', "")
            return line.startsWith('[') && (tag.endsWith(" Error") || tag.endsWith(" Warning"))
        }

        const val CHANNEL_ID = "appapp_notifications"
        const val CHANNEL_NAME = "Notifications"
        private const val ALARM_PREFS = "runtime_scheduled_alarms"
        private val alarmLock = Any()

        /**
         * Creates the notification channel. Safe to call repeatedly, and callable from a
         * broadcast receiver running in a process where MainActivity never started.
         */
        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications posted by web apps"
                enableVibration(true)
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        /** A standalone app built without exact-alarm access has no Alarms & reminders screen to offer. */
        private fun declaresExactAlarmAccess(context: Context): Boolean =
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.contains("android.permission.SCHEDULE_EXACT_ALARM") == true

        fun canScheduleExact(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            return alarmManager.canScheduleExactAlarms()
        }

        /** Arms the alarm and records it so it can be restored after a reboot. */
        fun scheduleAlarm(
            context: Context,
            subappId: String,
            id: Int,
            triggerAtMillis: Long,
            title: String,
            message: String
        ): Boolean {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pendingIntent = alarmPendingIntent(
                context, subappId, id, title, message,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ) ?: return false

            return synchronized(alarmLock) {
                try {
                    // Exact when the app holds the access (a subapp asks for it when it needs it),
                    // approximate otherwise.
                    if (canScheduleExact(context)) {
                        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                    } else {
                        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                    }
                    persistAlarm(context, subappId, id, triggerAtMillis, title, message)
                    true
                } catch (e: Exception) {
                    false
                }
            }
        }

        fun cancelAlarm(context: Context, subappId: String, id: Int) {
            synchronized(alarmLock) {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                alarmPendingIntent(context, subappId, id, "", "", PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                    ?.let { alarmManager.cancel(it) }
                forgetPersistedAlarm(context, subappId, id)
            }
        }

        /** Re-arms every still-future alarm; called after boot and after app replacement. */
        fun reschedulePersistedAlarms(context: Context) {
            SubappRepository(context).ensureMigrated().forEach { reschedulePersistedAlarms(context, it.id) }
        }

        /** Restore the alarms stored for this subapp. */
        fun reschedulePersistedAlarms(context: Context, subappId: String) {
            synchronized(alarmLock) {
                val prefs = alarmPreferences(context, subappId)
                val stored = JSONObject(prefs.getString(ALARM_PREFS, "{}") ?: "{}")
                val now = System.currentTimeMillis()
                stored.keys().asSequence().toList().forEach { key ->
                    val entry = stored.optJSONObject(key) ?: return@forEach
                    val at = entry.optLong("at")
                    if (at <= now) stored.remove(key)
                }
                prefs.edit().putString(ALARM_PREFS, stored.toString()).commit()
                stored.keys().asSequence().toList().forEach { key -> key.toIntOrNull()?.let { cancelLegacyAlarm(context, it) } }
                stored.keys().asSequence().toList().forEach { key ->
                    val entry = stored.optJSONObject(key) ?: return@forEach
                    val id = key.toIntOrNull() ?: return@forEach
                    scheduleAlarm(context, subappId, id, entry.optLong("at"), entry.optString("title"), entry.optString("message"))
                }
            }
        }

        /** Whether [subappId] has any persisted scheduled notification (used by the grant migration). */
        fun hasPersistedAlarms(context: Context, subappId: String): Boolean = runCatching {
            JSONObject(alarmPreferences(context, subappId).getString(ALARM_PREFS, "{}") ?: "{}").length() > 0
        }.getOrDefault(false)

        fun forgetPersistedAlarm(context: Context, subappId: String, id: Int) {
            synchronized(alarmLock) {
                val prefs = alarmPreferences(context, subappId)
                val stored = JSONObject(prefs.getString(ALARM_PREFS, "{}") ?: "{}")
                stored.remove(id.toString())
                prefs.edit().putString(ALARM_PREFS, stored.toString()).commit()
            }
        }

        private fun persistAlarm(context: Context, subappId: String, id: Int, at: Long, title: String, message: String) {
            val prefs = alarmPreferences(context, subappId)
            val stored = JSONObject(prefs.getString(ALARM_PREFS, "{}") ?: "{}")
            stored.put(id.toString(), JSONObject().put("at", at).put("title", title).put("message", message))
            prefs.edit().putString(ALARM_PREFS, stored.toString()).commit()
        }

        private fun alarmPendingIntent(
            context: Context,
            subappId: String,
            id: Int,
            title: String,
            message: String,
            flags: Int
        ): PendingIntent? {
            val intent = Intent(context, ScheduledNotificationReceiver::class.java).apply {
                data = Uri.parse("appapp-alarm://subapp/$subappId/notification/$id")
                putExtra(ScheduledNotificationReceiver.EXTRA_ID, id)
                putExtra(ScheduledNotificationReceiver.EXTRA_SUBAPP_ID, subappId)
                putExtra(ScheduledNotificationReceiver.EXTRA_TITLE, title)
                putExtra(ScheduledNotificationReceiver.EXTRA_MESSAGE, message)
            }
            return PendingIntent.getBroadcast(context, scopedId(subappId, id), intent, flags)
        }

        private fun cancelLegacyAlarm(context: Context, id: Int) {
            val legacyIntent = Intent(context, ScheduledNotificationReceiver::class.java)
            PendingIntent.getBroadcast(context, id, legacyIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                ?.let { pending ->
                    (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending)
                    pending.cancel()
                }
        }

        private fun alarmPreferences(context: Context, subappId: String) =
            context.getSharedPreferences("${ALARM_PREFS}_$subappId", Context.MODE_PRIVATE)

        fun scopedId(subappId: String, id: Int): Int = 31 * subappId.hashCode() + id

        private fun notificationPreferences(context: Context, subappId: String) =
            context.getSharedPreferences("runtime_notifications_$subappId", Context.MODE_PRIVATE)

        fun recordTimerStop(context: Context, subappId: String, id: Int, at: Long) {
            notificationPreferences(context, subappId).edit().putLong("stop_$id", at).commit()
        }

        private fun rememberNotification(context: Context, subappId: String, id: Int) {
            val prefs = context.getSharedPreferences("runtime_notifications_$subappId", Context.MODE_PRIVATE)
            prefs.edit().putStringSet("ids", prefs.getStringSet("ids", emptySet()).orEmpty() + id.toString()).apply()
        }

        private fun forgetNotification(context: Context, subappId: String, id: Int) {
            val prefs = context.getSharedPreferences("runtime_notifications_$subappId", Context.MODE_PRIVATE)
            prefs.edit().putStringSet("ids", prefs.getStringSet("ids", emptySet()).orEmpty() - id.toString()).apply()
        }

        fun cancelAllForSubapp(context: Context, subappId: String) {
            val notificationPrefs = context.getSharedPreferences("runtime_notifications_$subappId", Context.MODE_PRIVATE)
            notificationPrefs.getStringSet("ids", emptySet()).orEmpty().forEach { raw ->
                raw.toIntOrNull()?.let { NotificationManagerCompat.from(context).cancel(subappId, it) }
            }
            NotificationManagerCompat.from(context).cancel(subappId, SubappNotificationStyle.SUMMARY_ID)
            notificationPrefs.edit().clear().commit()
            val alarms = alarmPreferences(context, subappId)
            val ids = runCatching {
                val keys = JSONObject(alarms.getString(ALARM_PREFS, "{}") ?: "{}").keys()
                buildList { while (keys.hasNext()) keys.next().toIntOrNull()?.let(::add) }
            }.getOrDefault(emptyList())
            ids.forEach { cancelAlarm(context, subappId, it) }
            alarms.edit().clear().commit()
        }
    }
}
