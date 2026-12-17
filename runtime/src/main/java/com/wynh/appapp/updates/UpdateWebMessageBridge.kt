package com.wynh.appapp.updates

import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wynh.appapp.ai.AiOriginPolicy
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class UpdateWebMessageBridge(private val activity: AppCompatActivity, private val web: WebView, private val record: SubappRecord) {
    fun install() {
        val host = activity.runtimeHost?.takeIf { it.supportsSubappUpdates } ?: return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val origin = "https://${record.id}.app.local"
        var reviewing = false
        val api = host.subappUpdates(activity, record)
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
                },
                api = api,
                visible = { activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) },
                launch = { work -> activity.lifecycleScope.launch { work() } },
                send = { text -> if (!activity.isDestroyed) reply.postMessage(text) },
                progress = { phase, fraction ->
                    val detail = JsonObject().apply {
                        addProperty("phase", phase)
                        if (fraction != null) addProperty("fraction", fraction) else add("fraction", JsonNull.INSTANCE)
                    }
                    web.post { web.evaluateJavascript("window.dispatchEvent(new CustomEvent('app2:update-progress',{detail:$detail}));", null) }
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
            onOpen: () -> Unit,
            api: SubappUpdateApi? = null,
            visible: () -> Boolean = { true },
            launch: (suspend () -> Unit) -> Unit = {},
            send: (String) -> Unit = {},
            progress: (String, Float?) -> Unit = { _, _ -> },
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
                        // Level 14: review(), install(), result(), hostReview(), installHost(), setAutoCheck().
                        addProperty("review", api != null)
                    }
                    JsonObject().apply {
                        addProperty("id", id)
                        add("value", value)
                    }.toString()
                }
                "review", "install", "result", "hostReview", "installHost", "setAutoCheck", "drawUpdates" -> {
                    if (api == null) return errorReply(id, "unsupported", "Unsupported update command.")
                    val options = data.get("options")?.takeIf { it.isJsonObject }?.asJsonObject
                    when (action) {
                        "result" -> return valueReply(id, api.takeResult())
                        "drawUpdates" -> { api.pageDrawsUpdates(); return valueReply(id, true) }
                        "setAutoCheck" -> {
                            val on = options?.get("enabled")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                                ?: return errorReply(id, "invalid_request", "Missing enabled.")
                            api.setAutoCheck(on)
                            return valueReply(id, true)
                        }
                    }
                    val token = options?.get("token")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    if (action == "install" && (token == null || token.length > 100)) return errorReply(id, "invalid_request", "Missing update token.")
                    if ((action == "install" || action == "installHost") && !visible()) return errorReply(id, "not_visible", "Updates can only be installed while the app is visible.")
                    launch {
                        val reply = try {
                            val value = when (action) {
                                "review" -> api.review()
                                "install" -> api.install(token!!, progress)
                                "hostReview" -> api.hostReview()
                                else -> api.installHost(progress)
                            }
                            valueReply(id, value)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: UpdateApiException) {
                            errorReply(id, e.code, e.message.orEmpty())
                        } catch (e: Exception) {
                            errorReply(id, "failed", e.message ?: "Update failed.")
                        }
                        send(reply)
                    }
                    null
                }
                else -> errorReply(id, "invalid_request", "Unsupported update command.")
            }
        }

        private fun valueReply(id: String, value: Any): String = JsonObject().apply {
            addProperty("id", id)
            when (value) {
                is JsonObject -> add("value", value)
                is Boolean -> addProperty("value", value)
                else -> addProperty("value", value.toString())
            }
        }.toString()

        private fun errorReply(id: String, code: String, message: String): String = JsonObject().apply {
            addProperty("id", id)
            add("error", JsonObject().apply {
                addProperty("code", code)
                addProperty("message", message)
            })
        }.toString()

        private fun JsonObject.addStringOrNull(key: String, value: String?) {
            if (value != null) addProperty(key, value) else add(key, JsonNull.INSTANCE)
        }
    }
}
