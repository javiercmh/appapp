package com.wynh.appapp.ai.network

import com.wynh.appapp.ai.AiImage
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ClaudeInferenceTest {
    private val key = "sk-ant-api03-TestKey0123456789abcdefghij"
    private fun json(raw: String) = JsonParser.parseString(raw).asJsonObject
    private fun body(request: Request) = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::json)

    private val effortAll = """{"supported":true,"low":{"supported":true},"medium":{"supported":true},"high":{"supported":true},"xhigh":{"supported":true},"max":{"supported":true}}"""
    private fun model(id: String, name: String, effort: String = effortAll) =
        """{"type":"model","id":"$id","display_name":"$name","capabilities":{"effort":$effort}}"""
    private fun page(vararg models: String, more: Boolean = false, last: String? = null) =
        """{"data":[${models.joinToString(",")}],"has_more":$more,"first_id":null,"last_id":${last?.let { "\"$it\"" } ?: "null"}}"""
    private val catalog = page(
        model("claude-opus-5-5", "Claude Opus 5.5"),
        model("claude-haiku-4-5", "Claude Haiku 4.5", """{"supported":false}"""))
    private fun reply(text: String, stop: String = "end_turn") =
        """{"type":"message","role":"assistant","model":"claude-opus-5-5","stop_reason":"$stop",
           "content":[{"type":"thinking","thinking":"","signature":"x"},{"type":"text","text":"$text"}]}"""

    private class Stub(var respond: (Request) -> Pair<Int, String>) {
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        val http = HttpGateway(OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
            val r = chain.request(); requests.add(r)
            val (status, body) = respond(r)
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(status).message("test")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(), HttpGateway.MIN_OUTPUT_UNITS)
    }

    @Test fun `verifyKey lists models with Claude headers and never generates`() = runBlocking {
        val stub = Stub { 200 to catalog }
        assertEquals(2, ClaudeInferenceRepository(stub.http) { null }.verifyKey(key))
        val request = stub.requests.single()
        assertEquals("/v1/models", request.url.encodedPath)
        assertEquals(key, request.header("x-api-key"))
        assertEquals(ClaudeInferenceRepository.API_VERSION, request.header("anthropic-version"))
        assertNull(request.header("Authorization"))
    }

    @Test fun `models follow pagination and read display names and effort levels`() = runBlocking {
        val stub = Stub { r ->
            200 to if (r.url.queryParameter("after_id") == null) page(model("claude-opus-5-5", "Claude Opus 5.5"), more = true, last = "claude-opus-5-5")
            else page(model("claude-haiku-4-5", "Claude Haiku 4.5", """{"supported":false}"""))
        }
        val models = ClaudeInferenceRepository(stub.http) { key }.models()
        assertEquals(listOf("claude-opus-5-5", "claude-haiku-4-5"), models.map { it.slug })
        assertEquals("Claude Opus 5.5", models[0].displayName)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), models[0].reasoningLevels)
        assertTrue(models[1].reasoningLevels.isEmpty())
        assertTrue(models.all { it.images == true })
        assertEquals("claude-opus-5-5", stub.requests[1].url.queryParameter("after_id"))
    }

    @Test fun `generate sends a Messages request with system, effort and server fallback`() = runBlocking {
        val stub = Stub { r -> 200 to if (r.url.encodedPath.endsWith("/models")) catalog else reply("Hello, AppApp!") }
        val repo = ClaudeInferenceRepository(stub.http) { key }
        assertEquals("Hello, AppApp!", repo.generate("claude-opus-5-5", "Be brief.", "Hi", "high"))
        val request = stub.requests.last()
        assertEquals("/v1/messages", request.url.encodedPath)
        assertEquals(ClaudeInferenceRepository.FALLBACK_BETA, request.header("anthropic-beta"))
        val sent = body(request)
        assertEquals("claude-opus-5-5", sent.get("model").asString)
        assertEquals("Be brief.", sent.get("system").asString)
        assertEquals("high", sent.getAsJsonObject("output_config").get("effort").asString)
        assertEquals("default", sent.get("fallbacks").asString)
        assertFalse(sent.has("temperature") || sent.has("thinking"))
        assertEquals("user", sent.getAsJsonArray("messages")[0].asJsonObject.get("role").asString)
    }

    @Test fun `images go first as base64 sources and text last`() = runBlocking {
        val stub = Stub { r -> 200 to if (r.url.encodedPath.endsWith("/models")) catalog else reply("ok") }
        val repo = ClaudeInferenceRepository(stub.http) { key }
        repo.generate("claude-haiku-4-5", "", "Read it", null, listOf(AiImage("image/png", "QUJD")))
        val content = body(stub.requests.last()).getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content")
        assertEquals(2, content.size())
        val image = content[0].asJsonObject
        assertEquals("image", image.get("type").asString)
        assertEquals("base64", image.getAsJsonObject("source").get("type").asString)
        assertEquals("image/png", image.getAsJsonObject("source").get("media_type").asString)
        assertEquals("QUJD", image.getAsJsonObject("source").get("data").asString)
        assertEquals("Read it", content[1].asJsonObject.get("text").asString)
        repo.generate("claude-haiku-4-5", "", "", null, listOf(AiImage("image/png", "QUJD")))
        assertEquals(1, body(stub.requests.last()).getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content").size())
        repo.generate("claude-haiku-4-5", "", "Hi", null)
        assertEquals("Hi", body(stub.requests.last()).getAsJsonArray("messages")[0].asJsonObject.get("content").asString)
    }

    @Test fun `models without effort or fallback get neither`() = runBlocking {
        val stub = Stub { r -> 200 to if (r.url.encodedPath.endsWith("/models")) catalog else reply("ok") }
        val repo = ClaudeInferenceRepository(stub.http) { key }
        assertEquals("ok", repo.generate("claude-haiku-4-5", "", "Hi", null))
        val sent = body(stub.requests.last())
        assertFalse(sent.has("output_config") || sent.has("fallbacks") || sent.has("system"))
        assertNull(stub.requests.last().header("anthropic-beta"))

        val calls = stub.requests.size
        val rejected = assertThrows(ApiFailure::class.java) { runBlocking { repo.generate("claude-haiku-4-5", "", "Hi", "high") } }
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, rejected.kind)
        assertEquals(calls + 1, stub.requests.size) // only /models
    }

    @Test fun `stop reasons other than a finished turn are errors`() {
        assertEquals("done", ClaudeInferenceRepository.parseText(json(reply("done"))))
        assertEquals(ApiFailure.Kind.INCOMPLETE,
            assertThrows(ApiFailure::class.java) { ClaudeInferenceRepository.parseText(json(reply("part", "max_tokens"))) }.kind)
        assertEquals(ApiFailure.Kind.INVALID_RESPONSE,
            assertThrows(ApiFailure::class.java) { ClaudeInferenceRepository.parseText(json(reply("", "refusal"))) }.kind)
        assertThrows(ApiFailure::class.java) { ClaudeInferenceRepository.parseText(json("""{"stop_reason":"end_turn","content":[]}""")) }
    }

    @Test fun `errors keep Claude's explanation without the key`() = runBlocking {
        listOf(401 to ApiFailure.Kind.AUTHENTICATION, 402 to ApiFailure.Kind.USAGE_LIMIT, 403 to ApiFailure.Kind.PERMISSION,
            429 to ApiFailure.Kind.USAGE_LIMIT, 529 to ApiFailure.Kind.SERVICE).forEach { (status, kind) ->
            val stub = Stub { status to """{"type":"error","error":{"type":"x","message":"Problem with key $key"}}""" }
            val failure = assertThrows(ApiFailure::class.java) { runBlocking { ClaudeInferenceRepository(stub.http) { key }.models() } }
            assertEquals(kind, failure.kind)
            assertTrue(failure.userMessage.contains("Problem with key"))
            assertFalse(failure.userMessage.contains(key))
        }
    }
}
