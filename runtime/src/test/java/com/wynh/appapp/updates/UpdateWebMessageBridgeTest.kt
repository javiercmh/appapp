package com.wynh.appapp.updates

import com.google.gson.JsonParser
import com.wynh.appapp.host.SubappUpdateStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateWebMessageBridgeTest {
    @Test
    fun openPreservesExistingWireReplyAndRespectsDebounce() {
        var openedCount = 0
        val reply = UpdateWebMessageBridge.handleMessage(
            raw = """{"id":"u1","action":"open"}""",
            reviewing = false,
            status = { null },
            onOpen = { openedCount++ }
        )!!
        assertEquals(1, openedCount)
        val json = JsonParser.parseString(reply).asJsonObject
        assertEquals("u1", json.get("id").asString)
        assertTrue(json.get("opened").asBoolean)

        val debounced = UpdateWebMessageBridge.handleMessage(
            raw = """{"id":"u2","action":"open"}""",
            reviewing = true,
            status = { null },
            onOpen = { openedCount++ }
        )
        assertNull(debounced)
        assertEquals(1, openedCount)
    }

    @Test
    fun statusReturnsCachedVersionsWithoutCallingOpen() {
        val reply = UpdateWebMessageBridge.handleMessage(
            raw = """{"id":"u3","action":"status"}""",
            reviewing = false,
            status = {
                SubappUpdateStatus(
                    version = "1.8.1",
                    availableVersion = "1.9.0",
                    hostAvailableVersion = "1.17.0",
                    autoCheck = true,
                    linked = true,
                    source = "javiercmh/lingomage (main)"
                )
            },
            onOpen = { throw AssertionError("status must not open review") }
        )!!
        val value = JsonParser.parseString(reply).asJsonObject.getAsJsonObject("value")
        assertTrue(value.get("supported").asBoolean)
        assertEquals("1.8.1", value.get("version").asString)
        assertEquals("1.9.0", value.get("availableVersion").asString)
        assertEquals("1.17.0", value.get("hostAvailableVersion").asString)
        assertTrue(value.get("autoCheck").asBoolean)
        assertTrue(value.get("linked").asBoolean)
        assertEquals("javiercmh/lingomage (main)", value.get("source").asString)
    }

    @Test
    fun unknownActionReturnsInvalidRequestError() {
        val reply = UpdateWebMessageBridge.handleMessage(
            raw = """{"id":"u4","action":"install"}""",
            reviewing = false,
            status = { null },
            onOpen = {}
        )!!
        val json = JsonParser.parseString(reply).asJsonObject
        assertEquals("invalid_request", json.getAsJsonObject("error").get("code").asString)
        assertFalse(json.has("opened"))
    }
}
