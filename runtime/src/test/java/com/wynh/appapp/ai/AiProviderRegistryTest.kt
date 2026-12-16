package com.wynh.appapp.ai

import com.wynh.appapp.ai.network.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import org.junit.Assert.*
import org.junit.Test

class AiProviderRegistryTest {
    private class Fake : InferenceRepository {
        var connected = true
        override suspend fun models() = listOf(ModelChoice("same/id:é", "Model", listOf("high")))
        override suspend fun check(model: String) = "ok"
        override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<com.wynh.appapp.ai.AiImage>) = "ok"
    }
    @Test fun `combined model ids are stable collision free and route to their source`() = runBlocking {
        val a = Fake(); val b = Fake()
        val registry = AiProviderRegistry(listOf(AiProvider("chatgpt", "ChatGPT", a) { a.connected }, AiProvider("openrouter", "OpenRouter", b) { b.connected }))
        assertEquals("chatgpt", registry.exposed().id)
        registry.setExposure("combined")
        val models = registry.models("combined")
        assertEquals(2, models.size); assertNotEquals(models[0].slug, models[1].slug)
        assertEquals("ChatGPT · Model", models[0].displayName)
        assertEquals("OpenRouter · Model", models[1].displayName)
        assertEquals(listOf("high"), models[0].reasoningLevels)
        assertEquals(models, registry.models("combined"))
        models.forEachIndexed { index, model ->
            val route = registry.route("combined", model.slug)
            assertEquals(if (index == 0) "chatgpt" else "openrouter", route.provider.id)
            assertEquals("same/id:é", route.model)
        }
        a.connected = false
        assertTrue(registry.exposed().connected)
        assertEquals(1, registry.models("combined").size)
        b.connected = false
        assertFalse(registry.exposed().connected)
        assertThrows(ApiFailure::class.java) { registry.route("combined", models[1].slug) }
        Unit
    }
    @Test fun `selected disconnected provider stays selected and hidden calls fail`() = runBlocking {
        val a = Fake(); val b = Fake()
        val r = AiProviderRegistry(listOf(AiProvider("chatgpt", "ChatGPT", a) { a.connected }, AiProvider("openrouter", "OpenRouter", b) { b.connected }))
        assertThrows(ApiFailure::class.java) { r.route("openrouter", "same/id:é") }
        try { r.models("openrouter"); fail() } catch (e: ApiFailure) { assertEquals(ApiFailure.Kind.PROVIDER, e.kind) }
        r.setExposure("openrouter"); b.connected = false
        assertEquals("openrouter", r.exposed().id); assertFalse(r.exposed().connected)
        assertThrows(ApiFailure::class.java) { r.route("chatgpt", "same/id:é") }
        r.setExposure("combined")
        assertThrows(ApiFailure::class.java) { r.route("combined", "bad") }
        assertThrows(ApiFailure::class.java) { r.route("combined", "v1:chatgpt:%%%") }
        assertThrows(IllegalArgumentException::class.java) { r.setExposure("unknown") }
        Unit
    }
    @Test fun `exposure changes reject stale catalogs but do not mutate already resolved routes`() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val inference = object : InferenceRepository {
            override suspend fun models(): List<ModelChoice> { entered.complete(Unit); release.await(); return listOf(ModelChoice("m", "Model")) }
            override suspend fun check(model: String) = "ok"
            override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<com.wynh.appapp.ai.AiImage>) = "completed $model"
        }
        val registry = AiProviderRegistry(listOf(AiProvider("chatgpt", "ChatGPT", inference) { true }, AiProvider("openrouter", "OpenRouter", Fake()) { true }))
        val captured = registry.route("chatgpt", "m")
        val loading = async {
            try { registry.models("chatgpt"); fail("Old catalogs must not be returned") }
            catch (e: ApiFailure) { assertEquals(ApiFailure.Kind.PROVIDER, e.kind) }
        }
        entered.await(); registry.setExposure("openrouter"); release.complete(Unit); loading.await()
        assertEquals("chatgpt", captured.provider.id)
        assertEquals("completed m", captured.provider.inference.generate(captured.model, "", ""))
        Unit
    }

    @Test fun `dropdown choices follow readiness without changing a saved exposure`() {
        val a = Fake(); val b = Fake()
        val registry = AiProviderRegistry(listOf(AiProvider("chatgpt", "ChatGPT", a) { a.connected }, AiProvider("openrouter", "OpenRouter", b) { b.connected }))
        a.connected = false; b.connected = false
        assertTrue(registry.selectableExposures().isEmpty())
        assertEquals("chatgpt", registry.exposure)
        b.connected = true
        assertEquals(listOf("openrouter"), registry.selectableExposures().map { it.id })
        assertEquals("chatgpt", registry.exposure)
        a.connected = true
        assertEquals(listOf("chatgpt", "openrouter", "combined"), registry.selectableExposures().map { it.id })
        registry.setExposure("combined"); b.connected = false
        assertEquals(listOf("chatgpt"), registry.selectableExposures().map { it.id })
        assertEquals("combined", registry.exposure)
        assertTrue(registry.exposed().connected)
    }

    @Test fun `custom provider can be exposed alone or combined`() = runBlocking {
        val a = Fake(); val c = Fake()
        val r = AiProviderRegistry(listOf(AiProvider("chatgpt", "ChatGPT", a) { a.connected }, AiProvider("custom", "Custom endpoint", c) { c.connected }))
        r.setExposure("custom")
        assertEquals("custom", r.exposed().id)
        assertEquals("custom", r.route("custom", "same/id:é").provider.id)
        r.setExposure("combined")
        assertEquals(listOf("ChatGPT · Model", "Custom endpoint · Model"), r.models("combined").map { it.displayName })
    }

    @Test fun `gemini and multiple dynamic custom endpoints can be exposed alone or combined`() = runBlocking {
        val g = Fake(); val c1 = Fake(); val c2 = Fake()
        var dynamic = listOf(
            AiProvider("gemini", "Gemini", g) { g.connected },
            AiProvider("custom-11111111", "Server A", c1) { c1.connected },
            AiProvider("custom-22222222", "Server B", c2) { c2.connected }
        )
        val r = AiProviderRegistry({ dynamic }, "gemini")
        assertEquals("gemini", r.exposed().id)
        assertEquals("gemini", r.route("gemini", "same/id:é").provider.id)
        r.setExposure("custom-22222222")
        assertEquals("Server B", r.exposed().name)
        assertEquals("custom-22222222", r.route("custom-22222222", "same/id:é").provider.id)
        r.setExposure("combined")
        val combined = r.models("combined")
        assertEquals(listOf("Gemini · Model", "Server A · Model", "Server B · Model"), combined.map { it.displayName })
        assertEquals("custom-22222222", r.route("combined", combined[2].slug).provider.id)
        // Removing a custom endpoint leaves a saved exposure disconnected rather than crashing.
        r.setExposure("custom-22222222")
        dynamic = dynamic.filterNot { it.id == "custom-22222222" }
        assertFalse(r.exposed().connected)
        assertEquals("custom-22222222", r.exposed().id)
    }

    @Test fun `per-provider model allowlist filters catalogs and enforces routing in single and combined modes`() = runBlocking {
        class MultiFake(private val list: List<ModelChoice>) : InferenceRepository {
            override suspend fun models() = list
            override suspend fun check(model: String) = "ok"
            override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<com.wynh.appapp.ai.AiImage>) = "ok"
        }
        val g = MultiFake(listOf(ModelChoice("gemini-2.5-flash", "gemini-2.5-flash"), ModelChoice("gemini-2.5-pro", "gemini-2.5-pro"), ModelChoice("gemini-2.0-flash", "gemini-2.0-flash")))
        val c = MultiFake(listOf(ModelChoice("llama-3", "Llama 3"), ModelChoice("qwen-2", "Qwen 2")))
        val allow = mutableMapOf<String, List<String>>()
        val r = AiProviderRegistry(
            listOf(AiProvider("gemini", "Gemini", g) { true }, AiProvider("custom", "Server", c) { true }),
            initialExposure = "gemini",
            allowedModels = { allow[it] }
        )

        // Default (no filter): all models exposed
        assertEquals(3, r.models("gemini").size)

        // Filter Gemini and preserve user's custom order (2.5-pro before 2.5-flash)
        allow["gemini"] = listOf("gemini-2.5-pro", "gemini-2.5-flash")
        assertEquals(listOf("gemini-2.5-pro", "gemini-2.5-flash"), r.models("gemini").map { it.slug })
        assertEquals("gemini-2.5-flash", r.route("gemini", "gemini-2.5-flash").model)
        assertEquals(
            ApiFailure.Kind.INVALID_REQUEST,
            assertThrows(ApiFailure::class.java) { r.route("gemini", "gemini-2.0-flash") }.kind
        )

        // Combined mode merges each provider's ordered allowlist
        allow["gemini"] = listOf("gemini-2.5-flash")
        allow["custom"] = listOf("llama-3")
        r.setExposure("combined")
        val combined = r.models("combined")
        assertEquals(listOf("Gemini · gemini-2.5-flash", "Server · Llama 3"), combined.map { it.displayName })
        assertEquals("llama-3", r.route("combined", combined[1].slug).model)
        assertEquals(
            ApiFailure.Kind.INVALID_REQUEST,
            assertThrows(ApiFailure::class.java) { r.route("combined", AiProviderRegistry.combinedId("custom", "qwen-2")) }.kind
        )

        // Stale allowlist (none match live catalog) fails rather than silently exposing everything
        allow["gemini"] = listOf("retired-model")
        r.setExposure("gemini")
        try {
            r.models("gemini")
            fail("Expected invalid_request when no allowed models match")
        } catch (e: ApiFailure) {
            assertEquals(ApiFailure.Kind.INVALID_REQUEST, e.kind)
        }

        // Clearing filter restores all models
        allow.remove("gemini")
        assertEquals(3, r.models("gemini").size)
        assertEquals("Gemini", r.models("gemini")[0].group)
        assertEquals("gemini-2.5-flash", r.models("gemini")[0].label)
    }

    @Test fun `disabled providers are excluded from combined models and routing while keeping categories`() = runBlocking {
        val g = Fake(); val c = Fake()
        val enabled = mutableMapOf("gemini" to true, "custom" to false)
        val r = AiProviderRegistry(
            listOf(AiProvider("gemini", "Gemini", g) { true }, AiProvider("custom", "Work Server", c) { true }),
            initialExposure = "combined",
            providerEnabled = { enabled[it] ?: true }
        )
        assertTrue(r.exposed().connected)
        val onlyGemini = r.models("combined")
        assertEquals(1, onlyGemini.size)
        assertEquals("Gemini", onlyGemini[0].group)
        assertEquals("Model", onlyGemini[0].label)
        assertEquals("Gemini · Model", onlyGemini[0].displayName)
        assertEquals(
            ApiFailure.Kind.PROVIDER,
            assertThrows(ApiFailure::class.java) { r.route("combined", AiProviderRegistry.combinedId("custom", "same/id:é")) }.kind
        )
        enabled["gemini"] = false
        assertFalse(r.exposed().connected)
        assertThrows(ApiFailure::class.java) { runBlocking { r.models("combined") } }
        Unit
    }
}
