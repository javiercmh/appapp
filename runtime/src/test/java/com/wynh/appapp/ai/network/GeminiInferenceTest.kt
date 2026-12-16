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

class GeminiInferenceTest {
    private fun json(raw: String) = JsonParser.parseString(raw).asJsonObject
    private fun catalog(vararg ids: String) =
        """{"object":"list","data":[${ids.joinToString(",") { """{"id":"$it","object":"model","owned_by":"google"}""" }}]}"""
    private val success = """{"choices":[{"finish_reason":"stop","message":{"content":"Hello, AppApp!"}}]}"""

    private class Stub(private val maxOutputUnits: Int = HttpGateway.MIN_OUTPUT_UNITS, var respond: (Request) -> Pair<Int, String>) {
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
            val r = chain.request(); requests.add(r)
            val (status, body) = respond(r)
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(status).message("test")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val http = HttpGateway(client, maxOutputUnits)
    }

    @Test fun `models strip prefix, filter non-chat models, deduplicate and assign reasoning levels`() {
        val models = GeminiInferenceRepository.parseModels(json(catalog(
            "models/gemini-2.5-flash",
            "gemini-2.5-flash",
            "models/gemini-3-flash-preview",
            "models/gemini-4-neon",
            "models/gemini-2.0-flash",
            "models/gemma-3-27b-it",
            "models/gemini-embedding-001",
            "models/imagen-3.0-generate-002",
            "models/veo-2.0-generate-001",
            "models/aqa",
            "models/gemini-2.5-flash-preview-tts"
        )))
        assertEquals(
            listOf("gemini-2.5-flash", "gemini-3-flash-preview", "gemini-4-neon", "gemini-2.0-flash", "gemma-3-27b-it"),
            models.map { it.slug }
        )
        assertEquals(listOf("low", "medium", "high"), models[0].reasoningLevels)
        assertEquals(listOf("low", "medium", "high"), models[1].reasoningLevels)
        assertEquals(listOf("low", "medium", "high"), models[2].reasoningLevels)
        assertTrue(models[3].reasoningLevels.isEmpty())
        assertTrue(models[4].reasoningLevels.isEmpty())
        assertEquals(listOf(true, true, true, true, null), models.map { it.images })
    }

    @Test fun `empty model list is rejected and all-filtered list falls back to raw models`() {
        assertThrows(ApiFailure::class.java) { GeminiInferenceRepository.parseModels(json("""{"data":[]}""")) }
        assertThrows(ApiFailure::class.java) { GeminiInferenceRepository.parseModels(json("{}")) }
        val fallback = GeminiInferenceRepository.parseModels(json(catalog("models/embedding-001")))
        assertEquals(listOf("embedding-001"), fallback.map { it.slug })
    }

    @Test fun `verifyKey uses models endpoint, maps 400 and 401 to authentication, and never generates`() = runBlocking {
        val okStub = Stub { 200 to catalog("models/gemini-2.5-flash", "models/gemini-2.5-pro") }
        val repo = GeminiInferenceRepository(okStub.http) { "AIzaSyTestKey0123456789abcdef" }
        assertEquals(2, repo.verifyKey("AIzaSyCandidateKey0123456789"))
        assertEquals(1, okStub.requests.size)
        assertEquals("/v1beta/openai/models", okStub.requests[0].url.encodedPath)
        assertEquals("Bearer AIzaSyCandidateKey0123456789", okStub.requests[0].header("Authorization"))

        for (status in listOf(400, 401)) {
            val badStub = Stub { status to """[{"error":{"code":$status,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}]""" }
            val badRepo = GeminiInferenceRepository(badStub.http) { null }
            try {
                badRepo.verifyKey("AIzaSyInvalidKey0123456789abcdef")
                fail("Expected auth failure for HTTP $status")
            } catch (e: ApiFailure) {
                assertEquals(ApiFailure.Kind.AUTHENTICATION, e.kind)
                assertTrue(e.userMessage.contains("API key not valid"))
            }
        }
    }

    @Test fun `images become image_url content parts and plain text stays a string`() = runBlocking {
        val stub = Stub { r ->
            200 to if (r.url.encodedPath.endsWith("/models")) catalog("models/gemini-2.5-flash") else success
        }
        val repo = GeminiInferenceRepository(stub.http) { "AIzaSyTestKey0123456789abcdef" }
        fun sent(): com.google.gson.JsonObject {
            val buf = okio.Buffer(); stub.requests.last().body!!.writeTo(buf)
            return json(buf.readUtf8()).getAsJsonArray("messages").last().asJsonObject
        }
        repo.generate("gemini-2.5-flash", "", "Hi")
        assertEquals("Hi", sent().get("content").asString)
        repo.generate("gemini-2.5-flash", "", "Read it", null, listOf(AiImage("image/jpeg", "QUJD")))
        val parts = sent().getAsJsonArray("content")
        assertEquals("text", parts[0].asJsonObject.get("type").asString)
        assertEquals("Read it", parts[0].asJsonObject.get("text").asString)
        assertEquals("image_url", parts[1].asJsonObject.get("type").asString)
        assertEquals("data:image/jpeg;base64,QUJD", parts[1].asJsonObject.getAsJsonObject("image_url").get("url").asString)
        repo.generate("gemini-2.5-flash", "", "", null, listOf(AiImage("image/jpeg", "QUJD")))
        assertEquals(1, sent().getAsJsonArray("content").size())
    }

    @Test fun `generate sends OpenAI chat completions payload with optional reasoning_effort`() = runBlocking {
        val stub = Stub { r ->
            200 to if (r.url.encodedPath.endsWith("/models")) catalog("models/gemini-2.5-flash", "models/gemini-2.0-flash")
            else success
        }
        val repo = GeminiInferenceRepository(stub.http) { "AIzaSyTestKey0123456789abcdef" }
        assertEquals("Hello, AppApp!", repo.generate("gemini-2.5-flash", "Be brief.", "Hi", "medium"))
        val req = stub.requests.last()
        assertEquals("/v1beta/openai/chat/completions", req.url.encodedPath)
        assertEquals("Bearer AIzaSyTestKey0123456789abcdef", req.header("Authorization"))
        val buf = okio.Buffer(); req.body!!.writeTo(buf)
        val body = json(buf.readUtf8())
        assertEquals("gemini-2.5-flash", body.get("model").asString)
        assertFalse(body.get("stream").asBoolean)
        assertEquals("medium", body.get("reasoning_effort").asString)
        assertEquals("system", body.getAsJsonArray("messages")[0].asJsonObject.get("role").asString)
        assertEquals("user", body.getAsJsonArray("messages")[1].asJsonObject.get("role").asString)

        // Non-thinking model rejects reasoning_effort without calling chat/completions
        val countBefore = stub.requests.size
        try {
            repo.generate("gemini-2.0-flash", "", "Hi", "high")
            fail("Expected invalid_request")
        } catch (e: ApiFailure) {
            assertEquals(ApiFailure.Kind.INVALID_REQUEST, e.kind)
        }
        assertEquals(countBefore + 1, stub.requests.size) // only /models was called
    }

    @Test fun `provider errors carry Gemini message without leaking key`() = runBlocking {
        val key = "AIzaSySecretKey0123456789abcdef"
        listOf(401 to ApiFailure.Kind.AUTHENTICATION, 403 to ApiFailure.Kind.PERMISSION,
            429 to ApiFailure.Kind.USAGE_LIMIT, 500 to ApiFailure.Kind.SERVICE).forEach { (status, kind) ->
            val stub = Stub { status to """{"error":{"code":$status,"message":"Quota exceeded for key $key"}}""" }
            val repo = GeminiInferenceRepository(stub.http) { key }
            try { repo.models(); fail() } catch (e: ApiFailure) {
                assertEquals(kind, e.kind)
                assertTrue(e.userMessage.contains("Quota exceeded"))
                assertFalse(e.userMessage.contains(key))
            }
        }
    }

    @Test fun `parseText requires complete stop response`() {
        assertEquals("ok", GeminiInferenceRepository.parseText(json("""{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}""")))
        assertEquals(
            ApiFailure.Kind.INCOMPLETE,
            assertThrows(ApiFailure::class.java) {
                GeminiInferenceRepository.parseText(json("""{"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}"""))
            }.kind
        )
        assertThrows(ApiFailure::class.java) {
            GeminiInferenceRepository.parseText(json("""{"choices":[{"finish_reason":"content_filter","message":{"content":"blocked"}}]}"""))
        }
        assertThrows(ApiFailure::class.java) {
            GeminiInferenceRepository.parseText(json("""{"choices":[{"finish_reason":"stop","message":{"content":"hi","refusal":"no"}}]}"""))
        }
    }
}
