package com.wynh.appapp.updates

import com.google.gson.JsonObject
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
            raw = """{"id":"u4","action":"explode"}""",
            reviewing = false,
            status = { null },
            onOpen = {}
        )!!
        val json = JsonParser.parseString(reply).asJsonObject
        assertEquals("invalid_request", json.getAsJsonObject("error").get("code").asString)
        assertFalse(json.has("opened"))
    }

    private class FakeUpdates : SubappUpdateApi {
        val installs = mutableListOf<String>()
        var auto: Boolean? = null
        var draws = false
        override suspend fun review() = JsonObject().apply { addProperty("status", "available"); addProperty("token", "t1") }
        override suspend fun install(token: String, progress: (String, Float?) -> Unit): JsonObject {
            installs += token
            progress("download", 0.5f)
            if (token == "old") throw UpdateApiException("expired", "Review the update again.")
            return JsonObject().apply { addProperty("updated", true) }
        }
        override fun takeResult() = JsonObject().apply { addProperty("none", true) }
        override suspend fun hostReview() = JsonObject().apply { addProperty("available", false) }
        override suspend fun installHost(progress: (String, Float?) -> Unit) = JsonObject().apply { addProperty("installing", true) }
        override fun setAutoCheck(enabled: Boolean) { auto = enabled }
        override fun pageDrawsUpdates() { draws = true }
    }

    @Test
    fun bridgedUpdatesReplyWithDataAndCodes() {
        val api = FakeUpdates()
        val sent = mutableListOf<String>()
        val phases = mutableListOf<Pair<String, Float?>>()
        fun call(raw: String, visible: Boolean = true) = UpdateWebMessageBridge.handleMessage(raw, false, { null }, {}, api = api,
            visible = { visible }, launch = { work -> kotlinx.coroutines.runBlocking { work() } }, send = { sent += it },
            progress = { phase, fraction -> phases += phase to fraction })
        fun json(text: String) = JsonParser.parseString(text).asJsonObject

        val status = json(call("""{"id":"s","action":"status"}""")!!).getAsJsonObject("value")
        assertTrue(status.get("review").asBoolean)
        assertNull(call("""{"id":"r","action":"review"}"""))
        assertEquals("t1", json(sent.last()).getAsJsonObject("value").get("token").asString)
        assertNull(call("""{"id":"i","action":"install","options":{"token":"t1"}}"""))
        assertTrue(json(sent.last()).getAsJsonObject("value").get("updated").asBoolean)
        assertEquals(listOf("download" to 0.5f), phases)
        assertNull(call("""{"id":"i2","action":"install","options":{"token":"old"}}"""))
        assertEquals("expired", json(sent.last()).getAsJsonObject("error").get("code").asString)
        assertEquals("invalid_request", json(call("""{"id":"i3","action":"install"}""")!!).getAsJsonObject("error").get("code").asString)
        assertEquals("not_visible", json(call("""{"id":"i4","action":"install","options":{"token":"t1"}}""", visible = false)!!).getAsJsonObject("error").get("code").asString)
        assertTrue(json(call("""{"id":"x","action":"result"}""")!!).getAsJsonObject("value").get("none").asBoolean)
        call("""{"id":"a","action":"setAutoCheck","options":{"enabled":false}}""")
        assertEquals(false, api.auto)
        call("""{"id":"d","action":"drawUpdates"}""")
        assertTrue(api.draws)
        assertEquals(listOf("t1", "old"), api.installs)
    }

    @Test
    fun bridgedUpdatesAreUnsupportedWithoutTheHostApi() {
        val reply = UpdateWebMessageBridge.handleMessage("""{"id":"r","action":"review"}""", false, { null }, {})!!
        assertEquals("unsupported", JsonParser.parseString(reply).asJsonObject.getAsJsonObject("error").get("code").asString)
        val status = UpdateWebMessageBridge.handleMessage("""{"id":"s","action":"status"}""", false, { null }, {})!!
        assertFalse(JsonParser.parseString(status).asJsonObject.getAsJsonObject("value").get("review").asBoolean)
    }
}
