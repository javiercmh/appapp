package com.wynh.appapp.bridge

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Transport behind `AndroidStorage.writeFileAsync`: an origin-limited WebMessage listener that
 * receives the file body as UTF-8 bytes in an ArrayBuffer. Measured against a Java bridge call, the
 * page blocks only for encoding and posting, and the bytes reach native code without a Java string.
 *
 * Frame: a 4-byte big-endian header length, a UTF-8 JSON header `{id, doc, gen, seq, path}`, then the
 * body. The reply is `{"id":…,"ok":true|false}` to the frame that sent it. Writes are accepted
 * while the app is in the background (a save on `pagehide` must land); a page that a workspace
 * replacement made stale is refused by [NativeStorageBridge] as for synchronous writes.
 */
object AsyncFileChannel {
    /** Name of the injected object; the shim uses it, page code calls `writeFileAsync`. */
    const val NAME = "__app2Files"
    private const val MAX_HEADER_BYTES = 4096
    private val gson = Gson()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Installs the listener and returns [NAME], or null when this WebView cannot carry ArrayBuffers. */
    fun install(web: WebView, origin: String, bridge: NativeStorageBridge): String? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) return null
        WebViewCompat.addWebMessageListener(web, NAME, setOf(origin)) { _, message, source, _, reply ->
            if (source.toString().trimEnd('/') != origin || message.type != WebMessageCompat.TYPE_ARRAY_BUFFER) return@addWebMessageListener
            val frame = message.arrayBuffer
            val header = parseHeader(frame) ?: return@addWebMessageListener
            bridge.writeUtf8Async(header.document, header.generation, header.sequence, header.path, frame, header.bodyOffset) { ok ->
                val text = gson.toJson(mapOf("id" to header.id, "ok" to ok))
                main.post { runCatching { reply.postMessage(text) } }
            }
        }
        return NAME
    }

    class Header(val id: String, val document: String, val generation: String, val sequence: Int, val path: String, val bodyOffset: Int)

    /** Null for a frame that does not follow the format; such a frame is dropped without a reply. */
    fun parseHeader(frame: ByteArray): Header? {
        if (frame.size < 4) return null
        val length = ByteBuffer.wrap(frame, 0, 4).int
        if (length !in 2..MAX_HEADER_BYTES || 4 + length > frame.size) return null
        val json = runCatching { JsonParser.parseString(String(frame, 4, length, StandardCharsets.UTF_8)).asJsonObject }.getOrNull() ?: return null
        fun string(key: String) = json.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        val id = string("id")?.takeIf { it.length in 1..100 } ?: return null
        val document = string("doc")?.takeIf { it.length in 1..100 } ?: return null
        val generation = string("gen")?.takeIf { it.length in 1..100 } ?: return null
        val path = string("path") ?: return null
        val sequence = json.get("seq")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt?.takeIf { it > 0 } ?: return null
        return Header(id, document, generation, sequence, path, 4 + length)
    }
}
