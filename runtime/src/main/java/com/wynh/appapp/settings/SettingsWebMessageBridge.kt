package com.wynh.appapp.settings

import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wynh.appapp.ai.AiOriginPolicy
import com.wynh.appapp.bridge.NativeStorageBridge
import com.wynh.appapp.grants.SubappCapability
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.host.HostSettingsCapabilities
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.workspace.DataBackupOutcome
import com.wynh.appapp.workspace.SubappRecord

/**
 * Origin-restricted main-frame channel (`window.AppSettings`) exposing host-managed settings
 * (theme sync, AI providers, notifications, data-only JSON backup, and permissions) from inside
 * any subapp, both in App² and in Chimera standalone hosts. Credentials never cross this bridge.
 */
class SettingsWebMessageBridge(
    private val activity: AppCompatActivity,
    private val web: WebView,
    private val record: SubappRecord
) {
    fun install(): Boolean {
        val host = activity.runtimeHost?.takeIf { it.supportsIntegratedSettings } ?: return false
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false
        val origin = "https://${record.id}.app.local"
        WebViewCompat.addWebMessageListener(web, CHANNEL_NAME, setOf(origin)) { _, message, source, mainFrame, reply ->
            if (!AiOriginPolicy.allows(source.toString(), mainFrame, origin)) return@addWebMessageListener
            val launcher = host.dataBackupLauncher(activity)
            val response = processMessage(
                raw = message.data,
                send = { text -> if (!activity.isDestroyed) reply.postMessage(text) },
                dataBackupAvailable = launcher != null,
                onDataBackup = launcher?.let { backup ->
                    { action, token, respond ->
                        when (action) {
                            "exportData" -> backup.exportData(record, host.dialogContext(activity), respond)
                            "chooseRestore" -> backup.chooseRestore(record, host.dialogContext(activity), respond)
                            "restoreResult" -> respond(backup.takeRestoreResult(record))
                            else -> backup.applyRestore(record, token.orEmpty(), respond)
                        }
                    }
                },
                grants = object : PermissionAccess {
                    override fun state() = permissionState(activity, record.id)
                    override fun set(capability: SubappCapability, allowed: Boolean): JsonObject {
                        val before = SubappGrants.isGranted(activity, record.id, capability)
                        SubappGrants.setBySubapp(activity, record.id, capability, allowed)
                        return permissionState(activity, record.id).apply {
                            // Internet access is applied when the page loads, so the page reloads itself.
                            addProperty("reload", capability == SubappCapability.NETWORK && before != allowed)
                        }
                    }
                },
                isVisible = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    !activity.isFinishing && !activity.isDestroyed,
                capabilities = { host.settingsCapabilities(activity, record) },
                onTheme = { theme, followSystem -> host.onSubappThemeChanged(activity, theme, followSystem) },
                onOpenProvider = { providerId ->
                    host.openProviderSettings(activity, record, providerId) { dispatchSettingsClosed(web) }
                },
                onOpenNotifications = {
                    host.openNotificationSettings(activity, record) {
                        dispatchNotificationsClosed(activity, web, record.id)
                    }
                },
                onOpenBackup = {
                    host.openBackupSettings(activity, record) { dispatchSettingsClosed(web) }
                },
                onOpenPermissions = {
                    host.openPermissionsSettings(activity, record) {
                        dispatchPermissionsClosed(activity, web, record.id)
                    }
                }
            )
            if (response != null) reply.postMessage(response)
        }
        return true
    }

    /** `hostSettings.permissionState()` / `setPermission()` (level 14): the subapp's own permission screen. */
    internal interface PermissionAccess {
        fun state(): JsonObject
        fun set(capability: SubappCapability, allowed: Boolean): JsonObject
    }

    internal companion object {
        const val CHANNEL_NAME = "AppSettings"

        fun permissionState(context: android.content.Context, appId: String): JsonObject = JsonObject().apply {
            SubappCapability.entries.forEach { addProperty(it.key, SubappGrants.isGranted(context, appId, it)) }
            addProperty("androidNotifications", NotificationManagerCompat.from(context).areNotificationsEnabled())
        }
        private const val MAX_MESSAGE_CHARS = 2048

        private val BACKUP_ACTIONS = setOf("exportData", "chooseRestore", "applyRestore", "restoreResult")

        /**
         * Handles one settings message. Most actions reply at once through the return value; bridged backup
         * actions return null and reply later through [send] once the user finishes with Android's picker.
         */
        fun processMessage(
            raw: String?,
            send: (String) -> Unit = {},
            dataBackupAvailable: Boolean = false,
            onDataBackup: ((action: String, token: String?, respond: (DataBackupOutcome) -> Unit) -> Unit)? = null,
            grants: PermissionAccess? = null,
            isVisible: Boolean,
            capabilities: () -> HostSettingsCapabilities?,
            onTheme: (theme: String, followSystem: Boolean) -> Unit,
            onOpenProvider: (providerId: String) -> Unit,
            onOpenNotifications: () -> Unit,
            onOpenBackup: () -> Unit,
            onOpenPermissions: () -> Unit
        ): String? {
            if (raw == null || raw.length > MAX_MESSAGE_CHARS) return null
            val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return null
            if (!parsed.isJsonObject) return null
            val request = parsed.asJsonObject
            val id = stringProp(request, "id") ?: return null
            if (id.isEmpty() || id.length > 100) return null
            val options = request.get("options")?.takeIf { it.isJsonObject }?.asJsonObject
            val theme = options?.let { stringProp(it, "theme") }
            if (theme == "light" || theme == "dark") {
                onTheme(theme, boolProp(options, "followSystem"))
            }
            val action = stringProp(request, "action")
                ?: return errorReply(id, "invalid_request", "Missing settings action.")
            if (action == "theme") return valueReply(id, true)

            val caps = capabilities() ?: return errorReply(id, "unavailable", "Settings are unavailable.")
            if (action == "status") return valueReply(id, statusJson(caps, dataBackupAvailable && onDataBackup != null).apply {
                // Level 14: permissionState() and setPermission() let the app draw its own permission screen.
                addProperty("selfPermissions", caps.permissions && grants != null)
            })

            if (!isVisible) return errorReply(id, "not_visible", "Settings can only be opened while the app is visible.")
            if (action in BACKUP_ACTIONS) {
                val backup = onDataBackup
                if (!caps.backup || backup == null) return errorReply(id, "unavailable", "Data backup is unavailable for this app.")
                val token = options?.let { stringProp(it, "token") }
                if (action == "applyRestore" && (token == null || token.length > 100)) {
                    return errorReply(id, "invalid_request", "Missing restore token.")
                }
                backup(action, token) { outcome -> send(outcomeReply(id, outcome)) }
                return null
            }
            return when (action) {
                "provider" -> {
                    val provider = options?.let { stringProp(it, "provider") }?.trim().orEmpty()
                    if (provider.isEmpty() || caps.providers.none { it.id == provider }) {
                        errorReply(id, "unavailable", "Provider settings are unavailable.")
                    } else {
                        onOpenProvider(provider)
                        valueReply(id, true)
                    }
                }
                "notifications" -> {
                    if (!caps.notifications) errorReply(id, "unavailable", "Notification settings are unavailable.")
                    else {
                        onOpenNotifications()
                        valueReply(id, true)
                    }
                }
                "backup" -> {
                    if (!caps.backup) errorReply(id, "unavailable", "Data backup is unavailable for this app.")
                    else {
                        onOpenBackup()
                        valueReply(id, true)
                    }
                }
                "permissionState", "setPermission" -> {
                    if (!caps.permissions || grants == null) errorReply(id, "unavailable", "Permissions are unavailable.")
                    else if (action == "permissionState") valueReply(id, grants.state())
                    else {
                        val capability = options?.let { stringProp(it, "capability") }?.let(SubappCapability::fromKey)
                        val allowed = options?.get("allowed")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                        if (capability == null || allowed == null) errorReply(id, "invalid_request", "Missing capability or allowed.")
                        else valueReply(id, grants.set(capability, allowed))
                    }
                }
                "permissions" -> {
                    if (!caps.permissions) errorReply(id, "unavailable", "Permission settings are unavailable.")
                    else {
                        onOpenPermissions()
                        valueReply(id, true)
                    }
                }
                else -> errorReply(id, "invalid_request", "Unknown settings action.")
            }
        }

        private fun stringProp(obj: JsonObject, key: String): String? {
            val value = obj.get(key) ?: return null
            return if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
        }

        private fun boolProp(obj: JsonObject, key: String): Boolean {
            val value = obj.get(key) ?: return false
            return value.isJsonPrimitive && value.asJsonPrimitive.isBoolean && value.asBoolean
        }

        private fun outcomeReply(id: String, outcome: DataBackupOutcome): String = when (outcome) {
            is DataBackupOutcome.Saved -> valueReply(id, JsonObject().apply { addProperty("saved", true); addProperty("name", outcome.name) })
            DataBackupOutcome.Cancelled -> valueReply(id, JsonObject().apply { addProperty("cancelled", true) })
            is DataBackupOutcome.Chosen -> valueReply(id, JsonObject().apply { addProperty("token", outcome.token); addProperty("files", outcome.files) })
            DataBackupOutcome.Restored -> valueReply(id, JsonObject().apply { addProperty("restored", true) })
            DataBackupOutcome.NoResult -> valueReply(id, JsonObject().apply { addProperty("none", true) })
            is DataBackupOutcome.Failed -> errorReply(id, outcome.code, outcome.message)
        }

        private fun statusJson(caps: HostSettingsCapabilities, dataBackup: Boolean): JsonObject {
            val providers = JsonArray()
            caps.providers.forEach { item ->
                providers.add(JsonObject().apply {
                    addProperty("id", item.id)
                    addProperty("name", item.name)
                    addProperty("connected", item.connected)
                    addProperty("enabled", item.enabled)
                    if (item.kind != null) addProperty("kind", item.kind)
                    if (item.canAdd) addProperty("canAdd", true)
                })
            }
            return JsonObject().apply {
                add("providers", providers)
                if (caps.active != null) addProperty("active", caps.active) else add("active", JsonNull.INSTANCE)
                addProperty("aiGranted", caps.aiGranted)
                addProperty("notifications", caps.notifications)
                addProperty("backup", caps.backup)
                addProperty("dataBackup", caps.backup && dataBackup)
                addProperty("permissions", caps.permissions)
            }
        }

        private fun valueReply(id: String, value: Boolean): String =
            JsonObject().apply {
                addProperty("id", id)
                addProperty("value", value)
            }.toString()

        private fun valueReply(id: String, value: JsonElement): String =
            JsonObject().apply {
                addProperty("id", id)
                add("value", value)
            }.toString()

        private fun errorReply(id: String, code: String, message: String): String =
            JsonObject().apply {
                addProperty("id", id)
                add("error", JsonObject().apply {
                    addProperty("code", code)
                    addProperty("message", message)
                })
            }.toString()

        private fun dispatchSettingsClosed(web: WebView) {
            web.post {
                web.evaluateJavascript(
                    "window.dispatchEvent(new Event('app2:settings'));window.dispatchEvent(new Event('chimera:settings'));",
                    null
                )
            }
        }

        private fun dispatchNotificationsClosed(activity: AppCompatActivity, web: WebView, appId: String) {
            val notifGranted = SubappGrants.isGranted(activity, appId, SubappCapability.NOTIFICATIONS) &&
                NotificationManagerCompat.from(activity).areNotificationsEnabled()
            val alarmGranted = NativeStorageBridge.canScheduleExact(activity)
            web.post {
                web.evaluateJavascript(
                    "window.dispatchEvent(new Event('app2:settings'));" +
                        "window.dispatchEvent(new Event('chimera:settings'));" +
                        "window.dispatchEvent(new CustomEvent('app2:notifperm',{detail:{granted:$notifGranted}}));" +
                        "window.dispatchEvent(new CustomEvent('app2:alarmperm',{detail:{granted:$alarmGranted}}));",
                    null
                )
            }
        }

        private fun dispatchPermissionsClosed(activity: AppCompatActivity, web: WebView, appId: String) {
            val notifGranted = SubappGrants.isGranted(activity, appId, SubappCapability.NOTIFICATIONS) &&
                NotificationManagerCompat.from(activity).areNotificationsEnabled()
            web.post {
                web.evaluateJavascript(
                    "window.dispatchEvent(new Event('app2:settings'));" +
                        "window.dispatchEvent(new Event('chimera:settings'));" +
                        "window.dispatchEvent(new CustomEvent('app2:notifperm',{detail:{granted:$notifGranted}}));",
                    null
                )
            }
        }
    }
}
