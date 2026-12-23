package com.wynh.appapp.ai.network

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CustomEndpointInferenceTest {
    @Test fun `clean http and https urls are accepted and normalized`() {
        assertEquals("https://api.example.com/v1", CustomEndpoint.normalizeUrl(" https://api.example.com/v1/ "))
        assertEquals("http://10.0.0.5:8000/v1", CustomEndpoint.normalizeUrl("http://10.0.0.5:8000/v1/"))
        assertNull(CustomEndpoint.normalizeUrl("https://user:pw@api.example.com/v1"))
        assertNull(CustomEndpoint.normalizeUrl("https://api.example.com/v1?key=1"))
        assertNull(CustomEndpoint.normalizeUrl("https://api.example.com/v1#x"))
        assertNull(CustomEndpoint.normalizeUrl("not a url"))
    }
    @Test fun `keys must be printable ascii without whitespace`() {
        assertTrue(CustomEndpoint.validKey("sk-abc_123"))
        assertFalse(CustomEndpoint.validKey(""))
        assertFalse(CustomEndpoint.validKey("a b"))
        assertFalse(CustomEndpoint.validKey("a\nb"))
    }
    @Test fun `models are parsed de-duplicated and empty lists rejected`() {
        val ok = JsonParser.parseString("""{"data":[{"id":"a"},{"id":"a"},{"id":"b"},{"x":1}]}""").asJsonObject
        assertEquals(listOf("a", "b"), CustomEndpointInferenceRepository.parseModels(ok).map { it.slug })
        assertThrows(ApiFailure::class.java) { CustomEndpointInferenceRepository.parseModels(JsonParser.parseString("""{"data":[]}""").asJsonObject) }
        assertThrows(ApiFailure::class.java) { CustomEndpointInferenceRepository.parseModels(JsonParser.parseString("{}").asJsonObject) }
    }
    @Test fun `only a complete stop response yields text`() {
        fun text(json: String) = CustomEndpointInferenceRepository.parseText(JsonParser.parseString(json).asJsonObject)
        assertEquals("hi", text("""{"choices":[{"finish_reason":"stop","message":{"content":"hi"}}]}"""))
        assertEquals(ApiFailure.Kind.INCOMPLETE, assertThrows(ApiFailure::class.java) { text("""{"choices":[{"finish_reason":"length","message":{"content":"hi"}}]}""") }.kind)
        listOf("""{"choices":[{"finish_reason":"stop","message":{"refusal":"no","content":"hi"}}]}""",
            """{"choices":[{"finish_reason":"content_filter","message":{"content":""}}]}""").forEach { raw ->
            assertEquals(ApiFailure.Kind.REFUSED, assertThrows(ApiFailure::class.java) { text(raw) }.kind)
        }
        assertThrows(ApiFailure::class.java) { text("""{"choices":[]}""") }
    }

    @Test fun `plain http is limited to private addresses`() {
        CustomEndpoint.requirePrivateIfPlain("https://8.8.8.8/v1")
        CustomEndpoint.requirePrivateIfPlain("http://192.168.33.186:8000/v1")
        CustomEndpoint.requirePrivateIfPlain("http://10.1.2.3/v1")
        CustomEndpoint.requirePrivateIfPlain("http://100.101.1.1/v1")
        CustomEndpoint.requirePrivateIfPlain("http://127.0.0.1:8000/v1")
        CustomEndpoint.requirePrivateIfPlain("http://[fd12::1]/v1")
        org.junit.Assert.assertThrows(ApiFailure::class.java) { CustomEndpoint.requirePrivateIfPlain("http://8.8.8.8/v1") }
        org.junit.Assert.assertThrows(ApiFailure::class.java) { CustomEndpoint.requirePrivateIfPlain("http://100.128.0.1/v1") }
    }

    @Test fun `alias is optional, trimmed and bounded`() {
        assertNull(CustomEndpoint.normalizeAlias(null))
        assertNull(CustomEndpoint.normalizeAlias("   "))
        assertEquals("DFKI server", CustomEndpoint.normalizeAlias("  DFKI   server "))
        org.junit.Assert.assertThrows(ApiFailure::class.java) { CustomEndpoint.normalizeAlias("x".repeat(41)) }
        assertEquals("Custom endpoint", CustomEndpoint("https://a.example/v1", "k").displayName)
        assertEquals("Lab", CustomEndpoint("https://a.example/v1", "k", "Lab").displayName)
        // Saves from before aliases existed have no alias field.
        val old = com.google.gson.Gson().fromJson("""{"baseUrl":"https://a.example/v1","apiKey":"k"}""", CustomEndpoint::class.java)
        assertEquals("Custom endpoint", old.displayName)
        assertEquals(CustomEndpoint.LEGACY_ID, old.providerId)
    }

    @Test fun `stored list parses legacy single object and multiple endpoints`() {
        val legacy = CustomEndpoint.parseStoredList("""{"baseUrl":"https://a.example/v1/","apiKey":"key1","alias":"Lab"}""")
        assertEquals(1, legacy.size)
        assertEquals(CustomEndpoint.LEGACY_ID, legacy[0].providerId)
        assertEquals("https://a.example/v1", legacy[0].baseUrl)
        assertEquals("Lab", legacy[0].displayName)

        val id1 = CustomEndpoint.newId(emptySet())
        val id2 = CustomEndpoint.newId(setOf(id1))
        assertTrue(CustomEndpoint.isCustomProviderId(id1))
        assertTrue(CustomEndpoint.isCustomProviderId(id2))
        assertNotEquals(id1, id2)
        assertFalse(CustomEndpoint.isCustomProviderId("custom:bad"))
        assertFalse(CustomEndpoint.isCustomProviderId("openai"))

        val serialized = CustomEndpoint.serializeList(listOf(
            CustomEndpoint("https://a.example/v1", "k1", "Server A", id1),
            CustomEndpoint("https://b.example/v1", "k2", "Server B", id2)
        ))
        val restored = CustomEndpoint.parseStoredList(serialized)
        assertEquals(2, restored.size)
        assertEquals(listOf(id1, id2), restored.map { it.providerId })
        assertEquals(listOf("Server A", "Server B"), restored.map { it.displayName })
    }
}
