package com.wynh.appapp.ai

import com.wynh.appapp.ai.network.ModelChoice
import org.junit.Assert.assertEquals
import org.junit.Test

class AiModelFamiliesTest {
    private fun family(slug: String, name: String = slug) = AiModelFamilies.familyOf(ModelChoice(slug, name))

    @Test fun versionedNamesFormFamilies() {
        assertEquals("Gemini 4", family("gemini-4-neon"))
        assertEquals("Gemini 2.5", family("models/gemini-2.5-flash-lite"))
        assertEquals("Gemma 4", family("gemma-4-26b-a4b-it"))
        assertEquals("GPT 5.1", family("gpt-5.1-codex"))
        assertEquals("Llama 3.2", family("llama3.2:3b"))
        assertEquals("o3", family("o3-mini"))
    }

    @Test fun namesWithoutVersionFallBack() {
        assertEquals("Latest", family("gemini-flash-latest"))
        assertEquals("Other", family("text-embedding-004"))
        assertEquals("Other", family("qwen-7b"))
    }

    @Test fun aggregatorsGroupByVendor() {
        assertEquals("Google", family("google/gemini-2.5-pro", "Google: Gemini 2.5 Pro"))
        assertEquals("Mistral", family("mistral/small-3"))
    }

    @Test fun otherComesLastAndCatalogOrderIsKept() {
        val models = listOf("aqa", "gemma-3-4b-it", "gemini-4-neon", "gemma-3-12b-it").map { ModelChoice(it, it) }
        val groups = AiModelFamilies.group(models)
        assertEquals(listOf("Gemma 3", "Gemini 4", "Other"), groups.keys.toList())
        assertEquals(listOf("gemma-3-4b-it", "gemma-3-12b-it"), groups.getValue("Gemma 3").map { it.slug })
    }
}
