package com.wynh.appapp.settings

import com.google.gson.JsonParser
import com.wynh.appapp.host.HostProviderStatus
import com.wynh.appapp.host.HostSettingsCapabilities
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
}
