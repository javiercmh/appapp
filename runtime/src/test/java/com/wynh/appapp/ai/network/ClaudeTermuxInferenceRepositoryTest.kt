package com.wynh.appapp.ai.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ClaudeTermuxInferenceRepositoryTest {
    @Test
    fun returnsCompleteTextWithoutReformatting() {
        val json = """{"type":"result","is_error":false,"result":"A line\n  indented"}"""
        assertEquals("A line\n  indented", ClaudeTermuxInferenceRepository.parseResponse(json))
    }

    @Test
    fun rejectsPartialRepliesAndClaudeErrors() {
        val truncated = assertThrows(ApiFailure::class.java) {
            ClaudeTermuxInferenceRepository.parseResponse("""{"type":"result","is_error":false,"result":""")
        }
        assertEquals(ApiFailure.Kind.INVALID_RESPONSE, truncated.kind)
        val failed = assertThrows(ApiFailure::class.java) {
            ClaudeTermuxInferenceRepository.parseResponse("""{"type":"result","is_error":true,"result":"failure"}""")
        }
        assertEquals(ApiFailure.Kind.SERVICE, failed.kind)
    }
}
