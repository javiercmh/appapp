package com.wynh.appapp.ai

import com.wynh.appapp.ai.auth.EncryptedApiKeyStore
import com.wynh.appapp.ai.auth.EncryptedCredentialStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SubappAiStorageSpecTest {
    @Test fun `normalizeAppId accepts valid ids and rejects traversal or invalid characters`() {
        val valid = listOf(
            "781578c9-9cee-5148-9f02-88b2035e019a",
            "app_one-2",
            "a".repeat(128)
        )
        valid.forEach { id -> assertEquals(id, SubappAiStorageSpec.normalizeAppId(id)) }

        val invalid = listOf(
            "",
            "   ",
            " app",
            "app ",
            ".",
            "..",
            "../other",
            "a/b",
            "a\\b",
            "a b",
            "app:1",
            "a".repeat(129)
        )
        invalid.forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) {
                SubappAiStorageSpec.normalizeAppId(bad)
            }
        }
    }

    @Test fun `forApp isolates preferences files aliases and AAD per subapp`() {
        val a = SubappAiStorageSpec.forApp("11111111-1111-1111-1111-111111111111")
        val b = SubappAiStorageSpec.forApp("22222222-2222-2222-2222-222222222222")

        assertNotEquals(a.prefsName, b.prefsName)
        assertNotEquals(a.directoryName, b.directoryName)
        assertNotEquals(a.chatGptFile, b.chatGptFile)
        assertNotEquals(a.chatGptAlias, b.chatGptAlias)
        assertNotEquals(a.openRouterFile, b.openRouterFile)
        assertNotEquals(a.openRouterAlias, b.openRouterAlias)
        assertNotEquals(a.geminiFile, b.geminiFile)
        assertNotEquals(a.geminiAlias, b.geminiAlias)
        assertNotEquals(a.claudeFile, b.claudeFile)
        assertNotEquals(a.claudeAlias, b.claudeAlias)
        assertNotEquals(a.customFile, b.customFile)
        assertNotEquals(a.customAlias, b.customAlias)

        assertEquals(false, a.chatGptAad.contentEquals(b.chatGptAad))
        assertEquals(false, a.openRouterAad.contentEquals(b.openRouterAad))
        assertEquals(false, a.geminiAad.contentEquals(b.geminiAad))
        assertEquals(false, a.claudeAad.contentEquals(b.claudeAad))
        assertEquals(false, a.customAad.contentEquals(b.customAad))
    }

    @Test fun `legacySingleApp preserves legacy storage names aliases and AAD`() {
        val spec = SubappAiStorageSpec.forApp("781578c9-9cee-5148-9f02-88b2035e019a", legacySingleApp = true)
        assertEquals("appapp_ai", spec.prefsName)
        assertNull(spec.directoryName)
        assertEquals("appapp-chatgpt-credentials.enc", spec.chatGptFile)
        assertEquals(EncryptedCredentialStore.ALIAS, spec.chatGptAlias)
        assertArrayEquals(EncryptedCredentialStore.AAD, spec.chatGptAad)
        assertEquals("appapp-openrouter-key.enc", spec.openRouterFile)
        assertEquals(EncryptedApiKeyStore.ALIAS, spec.openRouterAlias)
        assertArrayEquals(EncryptedApiKeyStore.AAD, spec.openRouterAad)
        assertEquals("appapp-gemini-key.enc", spec.geminiFile)
        assertEquals(EncryptedApiKeyStore.GEMINI_ALIAS, spec.geminiAlias)
        assertArrayEquals(EncryptedApiKeyStore.GEMINI_AAD, spec.geminiAad)
        assertEquals("appapp-claude-key.enc", spec.claudeFile)
        assertEquals(EncryptedApiKeyStore.CLAUDE_ALIAS, spec.claudeAlias)
        assertArrayEquals(EncryptedApiKeyStore.CLAUDE_AAD, spec.claudeAad)
        assertEquals("appapp-custom-endpoint.enc", spec.customFile)
        assertEquals(EncryptedApiKeyStore.CUSTOM_ALIAS, spec.customAlias)
        assertArrayEquals(EncryptedApiKeyStore.CUSTOM_AAD, spec.customAad)
    }
}
