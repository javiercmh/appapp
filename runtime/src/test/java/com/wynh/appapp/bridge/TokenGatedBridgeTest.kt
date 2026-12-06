package com.wynh.appapp.bridge

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class TokenGatedBridgeTest {
    private val calls = mutableListOf<List<Any>>()
    private val token = TokenGatedBridge.newToken()
    private val bridge = TokenGatedBridge(token, mapOf(
        "write" to BridgeMethod(ArgType.STRING, ArgType.STRING) { calls += it; true },
        "schedule" to BridgeMethod(ArgType.INT, ArgType.STRING) { calls += it; it[0] },
        "toggle" to BridgeMethod(ArgType.BOOLEAN) { calls += it; "done" },
        "fail" to BridgeMethod { error("boom") },
        "read" to BridgeMethod(ArgType.STRING) { calls += it; "body \"quoted\"" },
        "stats" to BridgeMethod(ArgType.STRING) { mapOf("n" to 1) },
        "explode" to BridgeMethod(ArgType.STRING) { error("boom") }
    ))

    private fun result(json: String) = JsonParser.parseString(json).asJsonObject

    @Test fun `tokens are random 256-bit hex and compared exactly`() {
        assertTrue(token.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(token, TokenGatedBridge.newToken())
        assertTrue(TokenGatedBridge.tokenMatches(token, token))
        for (bad in listOf(null, "", token.dropLast(1), token + "0", token.replaceFirst(token[0], if (token[0] == 'a') 'b' else 'a'), "undefined")) {
            assertFalse(TokenGatedBridge.tokenMatches(token, bad))
        }
    }

    @Test fun `calls without the token are rejected without side effects`() {
        for (bad in listOf(null, "", "undefined", TokenGatedBridge.newToken())) {
            val r = result(bridge.call(bad, "write", """["data/a.json","x"]"""))
            assertFalse(r["ok"].asBoolean)
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun `valid calls dispatch with typed arguments and return an envelope`() {
        val r = result(bridge.call(token, "write", """["data/a.json","{\"a\":1}"]"""))
        assertTrue(r["ok"].asBoolean)
        assertTrue(r["value"].asBoolean)
        assertEquals(listOf<Any>("data/a.json", "{\"a\":1}"), calls.single())
        assertEquals(7, result(bridge.call(token, "schedule", """[7.9,"1767225600000"]"""))["value"].asInt)
        assertEquals("done", result(bridge.call(token, "toggle", "[true]"))["value"].asString)
    }

    @Test fun `unknown methods, wrong arity, wrong types and exceptions fail`() {
        val failures = listOf(
            "nope" to "[]", "write" to """["only one"]""", "write" to """["a","b","c"]""",
            "write" to """["a",null]""", "write" to """["a",{}]""", "schedule" to """["7","1"]""",
            "schedule" to """[null,"1"]""", "toggle" to "[1]", "toggle" to """["true"]""",
            "write" to "not json", "write" to """{"0":"a"}""", "fail" to "[]"
        )
        for ((method, args) in failures) assertFalse("$method $args", result(bridge.call(token, method, args))["ok"].asBoolean)
        assertFalse(result(bridge.call(token, null, "[]"))["ok"].asBoolean)
        assertFalse(result(bridge.call(token, "write", null))["ok"].asBoolean)
        assertTrue(calls.isEmpty())
    }

    @Test fun `argument coercion keeps the former bridge quirks`() {
        val p = { s: String -> JsonParser.parseString(s) }
        assertEquals("12", TokenGatedBridge.coerce(ArgType.STRING, p("12")))
        assertEquals("true", TokenGatedBridge.coerce(ArgType.STRING, p("true")))
        assertEquals(-3, TokenGatedBridge.coerce(ArgType.INT, p("-3.7")))
        assertEquals(Int.MAX_VALUE, TokenGatedBridge.coerce(ArgType.INT, p("1767225600000")))
        assertEquals(Int.MIN_VALUE, TokenGatedBridge.coerce(ArgType.INT, p("-1e20")))
        assertNull(TokenGatedBridge.coerce(ArgType.INT, p("[1]")))
        assertNull(TokenGatedBridge.coerce(ArgType.BOOLEAN, p("0")))
    }

    @Test fun `shim captures the token and recreates the public objects`() {
        val script = TokenGatedBridge.shimScript(token, mapOf("loadState" to BridgeMethod(ArgType.STRING, ArgType.STRING) { "" }))
        assertTrue(script.contains("\"$token\""))
        assertTrue(script.contains("delete window.${TokenGatedBridge.INTERFACE_NAME}"))
        assertTrue(script.contains("{\"loadState\":2}"))
        for (name in TokenGatedBridge.PUBLIC_NAMES) assertTrue(script.contains("\"$name\""))
    }

    @Test fun `text fast path needs the token and dispatches strings without JSON wrapping`() {
        for (bad in listOf(null, "", TokenGatedBridge.newToken())) assertEquals('e', bridge.callText(bad, "write", "a", "b")[0])
        assertTrue(calls.isEmpty())
        assertEquals("t", bridge.callText(token, "write", "data/a.json", "{\"a\":1}"))
        assertEquals(listOf<Any>("data/a.json", "{\"a\":1}"), calls.single())
        assertEquals("sbody \"quoted\"", bridge.callText(token, "read", "data/a.json", null))
        assertEquals("j{\"n\":1}", bridge.callText(token, "stats", "x", null))
    }

    @Test fun `text fast path refuses non-string methods, wrong arity and exceptions`() {
        calls.clear()
        val failures = listOf(
            bridge.callText(token, "schedule", "7", "x"), bridge.callText(token, "toggle", "true", null),
            bridge.callText(token, "fail", null, null), bridge.callText(token, "nope", "a", null),
            bridge.callText(token, "write", "only one", null), bridge.callText(token, "read", "a", "extra"),
            bridge.callText(token, "write", null, "b"), bridge.callText(token, null, "a", "b"),
            bridge.callText(token, "explode", "a", null)
        )
        for (result in failures) assertEquals(result, 'e', result[0])
        assertTrue(calls.isEmpty())
    }

    @Test fun `shim lists only all-string methods for the fast path`() {
        val script = TokenGatedBridge.shimScript(token, mapOf(
            "writeFile" to BridgeMethod(ArgType.STRING, ArgType.STRING) { true },
            "cancel" to BridgeMethod(ArgType.INT) { true },
            "clear" to BridgeMethod { true }
        ))
        assertTrue(script.contains("text={\"writeFile\":true}"))
    }

    @Test fun `problem lines are recognised by their tag`() {
        assertTrue(NativeStorageBridge.isProblemLine("[Storage Error] Refused write of 'x': y"))
        assertTrue(NativeStorageBridge.isProblemLine("[Notification Warning] z"))
        assertFalse(NativeStorageBridge.isProblemLine("[Storage] Wrote 3 chars"))
        assertFalse(NativeStorageBridge.isProblemLine("Storage Error] x"))
        assertFalse(NativeStorageBridge.isProblemLine("[Storage] mentions [x Error] later"))
    }

    @Test fun `internal methods stay out of the public objects and file methods are listed`() {
        val script = TokenGatedBridge.shimScript(token, mapOf(
            "writeFile" to BridgeMethod(ArgType.STRING, ArgType.STRING) { true },
            NativeStorageBridge.AWAIT_ASYNC_WRITES to BridgeMethod(ArgType.STRING, ArgType.INT) { true }
        ), asyncChannel = "__app2Files", fileMethods = setOf("writeFile", "readFile"))
        assertTrue(script.contains("arity={\"writeFile\":2}"))
        assertTrue(script.contains("files={\"writeFile\":true}"))
        assertTrue(script.contains("barrier=\"${NativeStorageBridge.AWAIT_ASYNC_WRITES}\""))
        assertTrue(script.contains("channelName=\"__app2Files\""))
    }
}
