package com.wynh.appapp.ai

import com.google.gson.JsonElement
import com.wynh.appapp.ai.network.ApiFailure

/** One validated image of an `ai.start` request: the declared type and plain base64 without whitespace. */
class AiImage(val mimeType: String, val base64: String) {
    fun dataUrl() = "data:$mimeType;base64,$base64"
    // Never print image bytes into logs or messages.
    override fun toString() = "AiImage($mimeType)"
}

/** Parser and validator for the optional `images` field of `ai.start`. */
object AiImages {
    const val MAX_COUNT = 4
    const val MAX_BYTES = 5 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 10 * 1024 * 1024
    val TYPES = listOf("image/jpeg", "image/png", "image/webp")

    /** Capabilities fragment advertised to the wrapper. */
    const val CAPABILITIES_JSON =
        """{"max":$MAX_COUNT,"maxBytes":$MAX_BYTES,"maxTotalBytes":$MAX_TOTAL_BYTES,"types":["image/jpeg","image/png","image/webp"]}"""

    fun parse(element: JsonElement?): List<AiImage> {
        if (element == null || element.isJsonNull) return emptyList()
        if (!element.isJsonArray) throw bad("images must be an array.")
        val items = element.asJsonArray
        if (items.size() > MAX_COUNT) throw bad("At most $MAX_COUNT images can be sent.")
        var total = 0L
        return items.map { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: throw bad("Each image needs mimeType and data.")
            val mime = obj.get("mimeType")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            val data = obj.get("data")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (mime == null || data == null) throw bad("Each image needs mimeType and data.")
            if (mime !in TYPES) throw bad("Unsupported image type. Use image/jpeg, image/png or image/webp.")
            val base64 = data.filterNot { it.isWhitespace() }
            // A decoded size can only be 3/4 of the text, so reject huge text before decoding it.
            if (base64.length / 4L * 3 > MAX_BYTES + 3) throw bad("An image is larger than ${MAX_BYTES / 1024 / 1024} MiB.")
            val bytes = try { java.util.Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { throw bad("Image data is not valid base64.") }
            if (bytes.isEmpty()) throw bad("An image is empty.")
            if (bytes.size > MAX_BYTES) throw bad("An image is larger than ${MAX_BYTES / 1024 / 1024} MiB.")
            total += bytes.size
            if (total > MAX_TOTAL_BYTES) throw bad("The images together are larger than ${MAX_TOTAL_BYTES / 1024 / 1024} MiB.")
            if (!matches(mime, bytes)) throw bad("Image data does not match its declared type.")
            AiImage(mime, base64)
        }
    }

    private fun matches(mime: String, b: ByteArray): Boolean = when (mime) {
        "image/jpeg" -> b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        "image/png" -> b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        "image/webp" -> b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP"
        else -> false
    }

    private fun bad(message: String) = ApiFailure(ApiFailure.Kind.INVALID_REQUEST, message)
}
