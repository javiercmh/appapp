package com.wynh.appapp.updates

import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wynh.appapp.ai.AiOriginPolicy
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.workspace.SubappRecord

class UpdateWebMessageBridge(private val activity: AppCompatActivity, private val web: WebView, private val record: SubappRecord) {
    fun install() {
        val host = activity.runtimeHost?.takeIf { it.supportsSubappUpdates } ?: return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val origin = "https://${record.id}.app.local"
        var reviewing = false
        WebViewCompat.addWebMessageListener(web, "AppUpdates", setOf(origin)) { _, message, source, mainFrame, reply ->
            if (!AiOriginPolicy.allows(source.toString(), mainFrame, origin)) return@addWebMessageListener
            val response = handleMessage(
                raw = message.data,
                reviewing = reviewing,
                status = { host.updateStatus(activity, record) },
                onOpen = {
                    reviewing = true
                    host.openUpdateReview(activity, record) {
                        web.post {
                            web.evaluateJavascript("window.dispatchEvent(new Event('app2:updates'));", null)
                        }
                    }
                    web.postDelayed({ reviewing = false }, 2000)
                }
            )
            if (response != null) reply.postMessage(response)
        }
    }

    internal companion object {
        private const val MAX_MESSAGE_CHARS = 2048

        fun handleMessage(
            raw: String?,
            reviewing: Boolean,
            status: () -> SubappUpdateStatus?,
            onOpen: () -> Unit
        ): String? {
            if (raw == null || raw.length > MAX_MESSAGE_CHARS) return null
            val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return null
            if (!parsed.isJsonObject) return null
            val data = parsed.asJsonObject
            val idElem = data.get("id") ?: return null
            if (!idElem.isJsonPrimitive || !idElem.asJsonPrimitive.isString) return null
            val id = idElem.asString
            if (id.isEmpty() || id.length > 100) return null
            val actionElem = data.get("action")
            val action = if (actionElem != null && actionElem.isJsonPrimitive && actionElem.asJsonPrimitive.isString) {
                actionElem.asString
            } else null

            return when (action) {
                "open" -> {
                    if (reviewing) return null
                    onOpen()
                    JsonObject().apply {
                        addProperty("id", id)
                        addProperty("opened", true)
                    }.toString()
                }
                "status" -> {
                    val info = status()
                    val value = JsonObject().apply {
                        addProperty("supported", true)
                        if (info != null) {
                            addStringOrNull("version", info.version)
                            addStringOrNull("availableVersion", info.availableVersion)
                            addStringOrNull("hostAvailableVersion", info.hostAvailableVersion)
                            addProperty("autoCheck", info.autoCheck)
                            addProperty("linked", info.linked)
                            addStringOrNull("source", info.source)
                        }
                    }
                    JsonObject().apply {
                        addProperty("id", id)
                        add("value", value)
                    }.toString()
                }
                else -> JsonObject().apply {
                    addProperty("id", id)
                    add("error", JsonObject().apply {
                        addProperty("code", "invalid_request")
                        addProperty("message", "Unsupported update command.")
                    })
                }.toString()
            }
        }

        private fun JsonObject.addStringOrNull(key: String, value: String?) {
            if (value != null) addProperty(key, value) else add(key, JsonNull.INSTANCE)
        }
    }
}
