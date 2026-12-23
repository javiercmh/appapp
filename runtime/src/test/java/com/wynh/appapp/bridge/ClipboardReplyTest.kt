package com.wynh.appapp.bridge

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardReplyTest {
    private fun reply(text: CharSequence?) = JsonParser.parseString(NativeStorageBridge.clipboardReply(text)).asJsonObject

    @Test fun keepsTheTextAsItIs() {
        val text = "Line \"one\"\n\n<two> & 三\u2028"
        assertEquals(text, reply(text).get("text").asString)
    }

    @Test fun noTextIsEmpty() = assertEquals("", reply(null).get("text").asString)

    @Test fun refusesOversizedText() {
        val limit = NativeStorageBridge.MAX_CLIPBOARD_CHARS
        assertEquals(limit, reply("a".repeat(limit)).get("text").asString.length)
        assertEquals("too_large", reply("a".repeat(limit + 1)).get("error").asString)
    }
}
