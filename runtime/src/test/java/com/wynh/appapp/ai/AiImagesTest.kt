package com.wynh.appapp.ai

import com.google.gson.JsonParser
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.chatUserContent
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class AiImagesTest {
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2)
    private val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun item(mime: String, data: String) = """{"mimeType":"$mime","data":"$data"}"""
    private fun parse(vararg items: String) = AiImages.parse(JsonParser.parseString("[${items.joinToString(",")}]"))
    private fun kind(block: () -> Unit): ApiFailure.Kind = try { block(); fail("expected failure"); error("unreachable") }
        catch (e: ApiFailure) { e.kind }
    private fun padded(head: ByteArray, size: Int) = head + ByteArray(size - head.size)

    @Test fun `valid jpeg png and webp are accepted`() {
        val images = parse(item("image/jpeg", b64(jpeg)), item("image/png", b64(png)), item("image/webp", b64(webp)))
        assertEquals(listOf("image/jpeg", "image/png", "image/webp"), images.map { it.mimeType })
        assertEquals("data:image/png;base64,${b64(png)}", images[1].dataUrl())
    }

    @Test fun `whitespace in base64 is removed`() {
        val raw = b64(jpeg)
        assertEquals(raw, parse(item("image/jpeg", raw.take(4) + "\\n" + raw.drop(4)))[0].base64)
    }

    @Test fun `missing null and empty images give an empty list`() {
        assertTrue(AiImages.parse(null).isEmpty())
        assertTrue(AiImages.parse(com.google.gson.JsonNull.INSTANCE).isEmpty())
        assertTrue(AiImages.parse(JsonParser.parseString("[]")).isEmpty())
    }

    @Test fun `more than four images are rejected`() {
        val one = item("image/jpeg", b64(jpeg))
        assertEquals(4, parse(one, one, one, one).size)
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(one, one, one, one, one) })
    }

    @Test fun `one image over 5 MiB is rejected`() {
        val big = b64(padded(jpeg, AiImages.MAX_BYTES + 1))
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(item("image/jpeg", big)) })
        val exact = b64(padded(jpeg, AiImages.MAX_BYTES))
        assertEquals(1, parse(item("image/jpeg", exact)).size)
    }

    @Test fun `images together over 10 MiB are rejected`() {
        val each = item("image/jpeg", b64(padded(jpeg, AiImages.MAX_BYTES)))
        assertEquals(2, parse(each, each).size)
        val extra = item("image/jpeg", b64(jpeg))
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(each, each, extra) })
    }

    @Test fun `unsupported type bad base64 and wrong magic bytes are rejected`() {
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(item("image/gif", b64(jpeg))) })
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(item("image/jpeg", "not base64!")) })
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(item("image/jpeg", b64(png))) })
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(item("image/webp", b64(jpeg))) })
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { parse(item("image/png", "")) })
    }

    @Test fun `malformed shapes are rejected`() {
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { AiImages.parse(JsonParser.parseString("\"x\"")) })
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { AiImages.parse(JsonParser.parseString("[1]")) })
        assertEquals(ApiFailure.Kind.INVALID_REQUEST, kind { AiImages.parse(JsonParser.parseString("""[{"mimeType":"image/png"}]""")) })
    }

    @Test fun `toString never prints image data`() {
        assertFalse(parse(item("image/jpeg", b64(jpeg)))[0].toString().contains(b64(jpeg)))
    }

    @Test fun `chat content is a plain string without images and parts with them`() {
        assertEquals("\"Hi\"", chatUserContent("Hi", emptyList()).toString())
        val parts = chatUserContent("", listOf(AiImage("image/png", "QUJD"))).asJsonArray
        assertEquals(1, parts.size())
        assertEquals("image_url", parts[0].asJsonObject.get("type").asString)
    }
}
