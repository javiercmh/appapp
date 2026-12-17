package com.wynh.appapp.settings

import com.google.gson.JsonParser
import com.wynh.appapp.host.HostProviderStatus
import com.wynh.appapp.host.HostSettingsCapabilities
import com.wynh.appapp.workspace.DataBackupOutcome
import com.wynh.appapp.grants.SubappCapability
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsWebMessageBridgeTest {
    private val sampleCaps = HostSettingsCapabilities(
        providers = listOf(
            HostProviderStatus("chatgpt", "ChatGPT", connected = true, enabled = true),
            HostProviderStatus("openrouter", "OpenRouter", connected = false, enabled = false),
            HostProviderStatus("custom-1", "DFKI", connected = true, enabled = false, kind = "custom"),
            HostProviderStatus("custom", "Custom endpoint", connected = false, enabled = false, kind = "custom", canAdd = true)
        ),
        active = "chatgpt",
        aiGranted = true,
        notifications = true,
        backup = false,
        permissions = true
    )

    @Test
    fun statusReturnsProvidersAndCapabilitiesWithoutCredentials() {
        var appliedTheme: Pair<String, Boolean>? = null
        val reply = SettingsWebMessageBridge.processMessage(
            raw = """{"id":"s1","action":"status","options":{"theme":"light","followSystem":true}}""",
            isVisible = false,
            capabilities = { sampleCaps },
            onTheme = { theme, follow -> appliedTheme = theme to follow },
            onOpenProvider = {},
            onOpenNotifications = {},
            onOpenBackup = {},
            onOpenPermissions = {}
        )!!

        assertEquals("light" to true, appliedTheme)
        val json = JsonParser.parseString(reply).asJsonObject
        assertEquals("s1", json.get("id").asString)
        val value = json.getAsJsonObject("value")
        assertEquals("chatgpt", value.get("active").asString)
        assertTrue(value.get("aiGranted").asBoolean)
        assertTrue(value.get("notifications").asBoolean)
        assertFalse(value.get("backup").asBoolean)
        assertTrue(value.get("permissions").asBoolean)

        val providers = value.getAsJsonArray("providers")
        assertEquals(4, providers.size())
        val customEntry = providers.get(2).asJsonObject
        assertEquals("custom-1", customEntry.get("id").asString)
        assertEquals("DFKI", customEntry.get("name").asString)
        assertEquals("custom", customEntry.get("kind").asString)
        assertFalse(customEntry.get("enabled").asBoolean)
        assertTrue(providers.get(3).asJsonObject.get("canAdd").asBoolean)
    }

    @Test
    fun uiActionsRequireVisibilityAndCapability() {
        val hiddenReply = SettingsWebMessageBridge.processMessage(
            raw = """{"id":"s2","action":"notifications"}""",
            isVisible = false,
            capabilities = { sampleCaps },
            onTheme = { _, _ -> },
            onOpenProvider = {},
            onOpenNotifications = { throw AssertionError("Should not open while hidden") },
            onOpenBackup = {},
            onOpenPermissions = {}
        )!!
        assertEquals("not_visible", JsonParser.parseString(hiddenReply).asJsonObject.getAsJsonObject("error").get("code").asString)

        val noBackupReply = SettingsWebMessageBridge.processMessage(
            raw = """{"id":"s3","action":"backup"}""",
            isVisible = true,
            capabilities = { sampleCaps },
            onTheme = { _, _ -> },
            onOpenProvider = {},
            onOpenNotifications = {},
            onOpenBackup = { throw AssertionError("Should not open when backup is false") },
            onOpenPermissions = {}
        )!!
        assertEquals("unavailable", JsonParser.parseString(noBackupReply).asJsonObject.getAsJsonObject("error").get("code").asString)
    }

    @Test
    fun opensAllowedProviderAndPermissionsWhenVisible() {
        var openedProvider: String? = null
        var openedPermissions = false
        val pReply = SettingsWebMessageBridge.processMessage(
            raw = """{"id":"s4","action":"provider","options":{"provider":"custom-1","theme":"dark"}}""",
            isVisible = true,
            capabilities = { sampleCaps },
            onTheme = { _, _ -> },
            onOpenProvider = { openedProvider = it },
            onOpenNotifications = {},
            onOpenBackup = {},
            onOpenPermissions = {}
        )!!
        assertEquals("custom-1", openedProvider)
        assertTrue(JsonParser.parseString(pReply).asJsonObject.get("value").asBoolean)

        val permReply = SettingsWebMessageBridge.processMessage(
            raw = """{"id":"s5","action":"permissions"}""",
            isVisible = true,
            capabilities = { sampleCaps },
            onTheme = { _, _ -> },
            onOpenProvider = {},
            onOpenNotifications = {},
            onOpenBackup = {},
            onOpenPermissions = { openedPermissions = true }
        )!!
        assertTrue(openedPermissions)
        assertTrue(JsonParser.parseString(permReply).asJsonObject.get("value").asBoolean)
    }

    @Test
    fun rejectsOversizedOrMalformedRequestsGracefully() {
        assertNull(
            SettingsWebMessageBridge.processMessage(
                raw = "x".repeat(2049),
                isVisible = true,
                capabilities = { sampleCaps },
                onTheme = { _, _ -> },
                onOpenProvider = {},
                onOpenNotifications = {},
                onOpenBackup = {},
                onOpenPermissions = {}
            )
        )
        assertNull(
            SettingsWebMessageBridge.processMessage(
                raw = """{"action":"status"}""",
                isVisible = true,
                capabilities = { sampleCaps },
                onTheme = { _, _ -> },
                onOpenProvider = {},
                onOpenNotifications = {},
                onOpenBackup = {},
                onOpenPermissions = {}
            )
        )
    }

    private fun call(
        raw: String,
        caps: HostSettingsCapabilities = sampleCaps.copy(backup = true),
        visible: Boolean = true,
        sent: MutableList<String> = mutableListOf(),
        dataBackupAvailable: Boolean = true,
        onDataBackup: ((String, String?, (DataBackupOutcome) -> Unit) -> Unit)? = null,
        grants: SettingsWebMessageBridge.PermissionAccess? = null
    ): String? = SettingsWebMessageBridge.processMessage(
        raw = raw,
        send = { sent += it },
        dataBackupAvailable = dataBackupAvailable,
        onDataBackup = onDataBackup,
        grants = grants,
        isVisible = visible,
        capabilities = { caps },
        onTheme = { _, _ -> },
        onOpenProvider = {},
        onOpenNotifications = {},
        onOpenBackup = {},
        onOpenPermissions = {}
    )

    private fun errorCode(reply: String): String =
        JsonParser.parseString(reply).asJsonObject.getAsJsonObject("error").get("code").asString

    @Test
    fun statusReportsBridgedBackupOnlyWhenTheHostHasIt() {
        val handler: (String, String?, (DataBackupOutcome) -> Unit) -> Unit = { _, _, _ -> }
        fun dataBackup(reply: String?) = JsonParser.parseString(reply).asJsonObject.getAsJsonObject("value").get("dataBackup").asBoolean
        assertTrue(dataBackup(call("""{"id":"d1","action":"status"}""", onDataBackup = handler)))
        assertFalse(dataBackup(call("""{"id":"d2","action":"status"}""", onDataBackup = null)))
        assertFalse(dataBackup(call("""{"id":"d3","action":"status"}""", caps = sampleCaps, onDataBackup = handler)))
    }

    @Test
    fun backupActionsReplyLaterWithTypedOutcomes() {
        val sent = mutableListOf<String>()
        val calls = mutableListOf<Pair<String, String?>>()
        val outcomes = ArrayDeque(listOf(
            DataBackupOutcome.Saved("LingoMage-backup.json"),
            DataBackupOutcome.Chosen("tok-1", 5),
            DataBackupOutcome.Failed("wrong_app", "Backup belongs to a different app."),
            DataBackupOutcome.Restored,
            DataBackupOutcome.Cancelled,
            DataBackupOutcome.NoResult
        ))
        val handler: (String, String?, (DataBackupOutcome) -> Unit) -> Unit = { action, token, respond ->
            calls += action to token
            respond(outcomes.removeFirst())
        }
        assertNull(call("""{"id":"b1","action":"exportData"}""", sent = sent, onDataBackup = handler))
        assertNull(call("""{"id":"b2","action":"chooseRestore"}""", sent = sent, onDataBackup = handler))
        assertNull(call("""{"id":"b3","action":"chooseRestore"}""", sent = sent, onDataBackup = handler))
        assertNull(call("""{"id":"b4","action":"applyRestore","options":{"token":"tok-1"}}""", sent = sent, onDataBackup = handler))
        assertNull(call("""{"id":"b5","action":"exportData"}""", sent = sent, onDataBackup = handler))
        assertNull(call("""{"id":"b6","action":"restoreResult"}""", sent = sent, onDataBackup = handler))
        assertEquals(listOf("exportData" to null, "chooseRestore" to null, "chooseRestore" to null, "applyRestore" to "tok-1", "exportData" to null, "restoreResult" to null), calls)

        val replies = sent.map { JsonParser.parseString(it).asJsonObject }
        assertEquals(listOf("b1", "b2", "b3", "b4", "b5", "b6"), replies.map { it.get("id").asString })
        assertTrue(replies[5].getAsJsonObject("value").get("none").asBoolean)
        assertTrue(replies[0].getAsJsonObject("value").get("saved").asBoolean)
        assertEquals("tok-1", replies[1].getAsJsonObject("value").get("token").asString)
        assertEquals(5, replies[1].getAsJsonObject("value").get("files").asInt)
        assertEquals("wrong_app", replies[2].getAsJsonObject("error").get("code").asString)
        assertTrue(replies[3].getAsJsonObject("value").get("restored").asBoolean)
        assertTrue(replies[4].getAsJsonObject("value").get("cancelled").asBoolean)
    }

    @Test
    fun backupActionsRefuseWithoutCapabilityTokenOrVisibility() {
        val handler: (String, String?, (DataBackupOutcome) -> Unit) -> Unit = { _, _, _ -> throw AssertionError("must not run") }
        assertEquals("unavailable", errorCode(call("""{"id":"r1","action":"exportData"}""", caps = sampleCaps, onDataBackup = handler)!!))
        assertEquals("unavailable", errorCode(call("""{"id":"r2","action":"exportData"}""", onDataBackup = null)!!))
        assertEquals("invalid_request", errorCode(call("""{"id":"r3","action":"applyRestore"}""", onDataBackup = handler)!!))
        assertEquals("not_visible", errorCode(call("""{"id":"r4","action":"chooseRestore"}""", visible = false, onDataBackup = handler)!!))
    }

    @Test
    fun appsSetTheirOwnPermissionsWithoutAHostScreen() {
        val granted = mutableMapOf<SubappCapability, Boolean>()
        var opened = false
        val grants = object : SettingsWebMessageBridge.PermissionAccess {
            override fun state() = JsonObject().apply { SubappCapability.entries.forEach { addProperty(it.key, granted[it] == true) } }
            override fun set(capability: SubappCapability, allowed: Boolean) = state().also { granted[capability] = allowed }.let { state() }
        }
        val caps = sampleCaps.copy(permissions = true)
        fun value(reply: String?) = JsonParser.parseString(reply).asJsonObject.getAsJsonObject("value")
        assertTrue(value(call("""{"id":"p0","action":"status"}""", caps = caps, grants = grants)).get("selfPermissions").asBoolean)
        assertFalse(value(call("""{"id":"p1","action":"permissionState"}""", caps = caps, grants = grants)).get("ai").asBoolean)
        assertTrue(value(call("""{"id":"p2","action":"setPermission","options":{"capability":"ai","allowed":true}}""", caps = caps, grants = grants)).get("ai").asBoolean)
        assertEquals(true, granted[SubappCapability.AI])
        assertEquals("invalid_request", errorCode(call("""{"id":"p3","action":"setPermission","options":{"capability":"camera","allowed":true}}""", caps = caps, grants = grants)!!))
        assertEquals("invalid_request", errorCode(call("""{"id":"p4","action":"setPermission","options":{"capability":"ai"}}""", caps = caps, grants = grants)!!))
        assertEquals("not_visible", errorCode(call("""{"id":"p5","action":"setPermission","options":{"capability":"ai","allowed":false}}""", caps = caps, visible = false, grants = grants)!!))
        assertEquals("unavailable", errorCode(call("""{"id":"p6","action":"permissionState"}""", caps = caps.copy(permissions = false), grants = grants)!!))
        assertFalse(value(call("""{"id":"p7","action":"status"}""", caps = caps)).get("selfPermissions").asBoolean)
        assertFalse(opened)
    }
}
