package com.wynh.appapp.ai

import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import kotlinx.coroutines.launch
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import androidx.lifecycle.Lifecycle
import com.wynh.appapp.runtime.R
import com.wynh.appapp.host.runtimeHost

/** Origin-limited asynchronous AI interface; the JavaScript side never receives credentials. */
class AiWebMessageBridge(
    private val activity: ComponentActivity,
    private val webView: WebView,
    private val appId: String,
    private val taskId: Int,
    private val manager: AppAiManager
) {
    private val origin = "https://${appId}.app.local"
    private val listenerName = "AppAI"

    fun install(): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false
        manager.observe(appId, webView, origin)
        WebViewCompat.addWebMessageListener(webView, listenerName, setOf(origin)) { _, message, source, isMainFrame, reply ->
            if (!AiOriginPolicy.allows(source.toString(), isMainFrame, origin)) return@addWebMessageListener
            try { handle(message, reply) }
            catch (_: Exception) {
                val id = runCatching { JsonParser.parseString(message.data).asJsonObject.get("id") }
                    .getOrNull()?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                if (id != null) fail(reply, id, "invalid_request", "Invalid AI command.")
            }
        }
        return true
    }

    private fun handle(message: WebMessageCompat, reply: JavaScriptReplyProxy) {
        val request = try { JsonParser.parseString(message.data ?: "{}").asJsonObject } catch (_: Exception) { return }
        val id = request.get("id")?.asString ?: return
        val action = request.get("action")?.asString ?: return
        when (action) {
            "providers" -> respond(reply, id, "result", com.google.gson.Gson().toJson(mapOf("providers" to listOf(manager.forApp(appId).registry.exposed()))))
            "models" -> activity.runOnUiThread { activity.lifecycleScope.launch { 
                try { val models = manager.exposedModels(appId, request.get("providerId")?.asString ?: "chatgpt"); respond(reply, id, "result", """{"models":${models.joinToString(prefix="[", postfix="]") { m ->
                    val extras = buildString {
                        if (m.group != null) append(""","group":${quote(m.group)}""")
                        if (m.label != null) append(""","label":${quote(m.label)}""")
                        if (m.images != null) append(""","images":${m.images}""")
                    }
                    """{"id":${quote(m.slug)},"name":${quote(m.displayName)},"reasoningLevels":${m.reasoningLevels.joinToString(prefix="[",postfix="]",transform=::quote)}$extras}"""
                }}}""") }
                catch (e: Exception) { fail(reply, id, (e as? com.wynh.appapp.ai.network.ApiFailure)?.kind?.name?.lowercase() ?: "models", e.message ?: "Could not load models.") }
            } }
            "start" -> {
                val data = request.getAsJsonObject("data") ?: JsonObject()
                val providerId = data.get("providerId")?.asString ?: "chatgpt"
                val model = data.get("model")?.asString ?: ""
                val instructions = data.get("instructions")?.asString ?: ""
                val input = data.get("input")?.asString ?: ""
                val effort = data.get("reasoningEffort")?.takeUnless { it.isJsonNull }?.asString
                val title = optionalText(data, "title")
                val body = optionalText(data, "body")
                val session = optionalText(data, "sessionId")
                if (title == null || body == null || session == null || (session.value?.length ?: 0) > 64) { fail(reply, id, "invalid_request", "Invalid request."); return }
                if (model.isBlank()) { fail(reply, id, "invalid_request", "No AI model was selected."); return }
                if (model.length > 8192 || providerId.length > 32) { fail(reply, id, "invalid_request", "Invalid AI provider or model."); return }
                if (input.length > 100_000 || instructions.length > 100_000) { fail(reply, id, "invalid_request", "Request input or instructions are too large."); return }
                val images = try { AiImages.parse(data.get("images")) }
                catch (e: com.wynh.appapp.ai.network.ApiFailure) { fail(reply, id, "invalid_request", e.userMessage); return }
                start(reply, id, providerId, model, instructions, input, effort, title.value, body.value, session.value, images)
            }
            // Capability probe: hosts without sessions answer every unknown action with invalid_request.
            // idle "visible": a session's idle window runs only while the app is on screen.
            // settings ["ai"]: ai.openSettings() opens the host's AI provider settings over this app.
            "capabilities" -> {
                val settings = if (activity.runtimeHost?.supportsAiSettings == true) ""","settings":["ai"]""" else ""
                respond(reply, id, "result", """{"sessions":1,"idle":"visible","maxOutputUnits":${manager.maxOutputUnits},"services":2,"images":${AiImages.CAPABILITIES_JSON}$settings}""")
            }
            "beginSession" -> {
                val data = request.getAsJsonObject("data") ?: JsonObject()
                val providerId = data.get("providerId")?.asString ?: "chatgpt"
                val model = data.get("model")?.asString ?: ""
                val title = optionalText(data, "title")
                val body = optionalText(data, "body")
                if (title == null || body == null) { fail(reply, id, "invalid_request", "Invalid request."); return }
                if (model.isBlank()) { fail(reply, id, "invalid_request", "No AI model was selected."); return }
                if (model.length > 8192 || providerId.length > 32) { fail(reply, id, "invalid_request", "Invalid AI provider or model."); return }
                // Checked on this activity at this moment, before any disclosure; no provider is contacted.
                if (!resumed()) { fail(reply, id, "background_service", "Background work can only be started while the app is on screen."); return }
                beginSession(reply, id, providerId, model, title.value, body.value)
            }
            "endSession" -> {
                val sessionId = request.getAsJsonObject("data")?.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                if (manager.endSession(appId, taskId, sessionId)) respond(reply, id, "result", "true")
                else fail(reply, id, "not_found", "Session not found.")
            }
            "result" -> {
                val requestId = request.get("requestId")?.asString ?: ""
                if (!manager.ownedByApp(requestId, appId)) { fail(reply, id, "not_found", "Request not found."); return }
                val result = manager.result(requestId)
                if (result == null) fail(reply, id, "not_found", "Request not found.")
                else if (!result.done) respond(reply, id, "pending", "null")
                else if (result.error != null) respond(reply, id, "error", errorJson(result.errorCode ?: "service", result.error))
                else respond(reply, id, "result", quote(result.text ?: ""))
            }
            "cancel", "acknowledge" -> {
                val requestId = request.get("requestId")?.asString ?: ""
                val result = manager.result(requestId)
                if (result != null && manager.ownedByApp(requestId, appId)) {
                    if (action == "acknowledge" && !result.done) { fail(reply, id, "invalid_request", "Only completed requests can be acknowledged."); return }
                    if (action == "cancel") manager.cancel(requestId) else manager.acknowledge(requestId)
                    respond(reply, id, "result", "true")
                } else fail(reply, id, "not_found", "Request not found.")
            }
            "openSettings" -> {
                val host = activity.runtimeHost
                if (host?.supportsAiSettings != true) { fail(reply, id, "unsupported", "Manage AI services in this app's settings."); return }
                // Only over a visible app, so a page in the background cannot pop a screen over another task.
                if (!resumed() || activity.isFinishing) { fail(reply, id, "not_visible", "AI settings can only be opened while the app is on screen."); return }
                // Replies at once (the user may stay longer than the wrapper's command wait); the
                // permission question follows when they leave the screen.
                host.openAiSettings(activity, appId) {}
                respond(reply, id, "result", "true")
            }
            "servicesList" -> respond(reply, id, "result", services.list().toString())
            "servicesConnect", "servicesSetEnabled", "servicesSetModels", "servicesAllowPaid", "servicesDisconnect", "servicesModels", "servicesSaveKey" ->
                handleServices(action, request, reply, id)
            else -> fail(reply, id, "invalid_request", "Unsupported AI command.")
        }
    }

    private val services = AiServices(activity, appId, manager)

    private fun handleServices(action: String, request: JsonObject, reply: JavaScriptReplyProxy, id: String) {
        val data = request.getAsJsonObject("data") ?: JsonObject()
        val providerId = data.get("providerId")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
        if (action != "servicesAllowPaid" && (providerId.isEmpty() || providerId.length > 64)) {
            fail(reply, id, "invalid_request", "Invalid AI provider."); return
        }
        fun done(error: String?) {
            if (error == null) respond(reply, id, "result", "true")
            else fail(reply, id, error, when (error) {
                "not_visible" -> "This can only be done while the app is on screen."
                "busy" -> "Another AI sheet is already open."
                "unknown_provider" -> "Unknown AI provider."
                else -> "Could not complete the request."
            })
        }
        when (action) {
            "servicesConnect" -> done(services.connect(providerId))
            "servicesSaveKey" -> {
                fun text(name: String) = data.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val key = text("key")
                if (key == null) { fail(reply, id, "invalid_request", "Invalid request."); return }
                activity.runOnUiThread { activity.lifecycleScope.launch {
                    try { respond(reply, id, "result", """{"providerId":${quote(services.saveKey(providerId, key, text("url"), text("name")))}}""") }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: AiServices.KeyRefusal) { fail(reply, id, e.code, e.message.orEmpty()) }
                    catch (e: Exception) { fail(reply, id, (e as? com.wynh.appapp.ai.network.ApiFailure)?.kind?.name?.lowercase() ?: "service", e.message ?: "Could not save the key.") }
                } }
            }
            "servicesSetEnabled" -> {
                val enabled = data.get("enabled")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                if (enabled == null) fail(reply, id, "invalid_request", "Invalid request.") else done(services.setEnabled(providerId, enabled))
            }
            "servicesSetModels" -> {
                val element = data.get("models")
                val slugs = when {
                    element == null || element.isJsonNull -> null
                    element.isJsonArray && element.asJsonArray.size() <= 500 &&
                        element.asJsonArray.all { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.length <= 8192 } ->
                        element.asJsonArray.map { it.asString }
                    else -> { fail(reply, id, "invalid_request", "Invalid model list."); return }
                }
                done(services.setModels(providerId, slugs))
            }
            "servicesAllowPaid" -> {
                val allow = data.get("allow")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                if (allow == null) fail(reply, id, "invalid_request", "Invalid request.") else done(services.setAllowPaid(allow))
            }
            "servicesDisconnect" -> activity.runOnUiThread { activity.lifecycleScope.launch {
                try { done(services.disconnect(providerId)) }
                catch (e: Exception) { fail(reply, id, (e as? com.wynh.appapp.ai.network.ApiFailure)?.kind?.name?.lowercase() ?: "service", e.message ?: "Could not disconnect.") }
            } }
            "servicesModels" -> activity.runOnUiThread { activity.lifecycleScope.launch {
                try { respond(reply, id, "result", services.models(providerId).toString()) }
                catch (e: Exception) { fail(reply, id, (e as? com.wynh.appapp.ai.network.ApiFailure)?.kind?.name?.lowercase() ?: "models", e.message ?: "Could not load models.") }
            } }
        }
    }

    private class OptionalText(val value: String?)

    /** Absent or null is allowed; any other non-string value is invalid. Length is bounded natively. */
    private fun optionalText(data: JsonObject, key: String): OptionalText? {
        val element = data.get(key)
        if (element == null || element.isJsonNull) return OptionalText(null)
        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return null
        return OptionalText(element.asString)
    }

    /** Brings this activity's task forward from the notification; derived from the host, never from the page. */
    private fun openIntent(): Intent = checkNotNull(activity.runtimeHost) { "No runtime host" }.returnIntent(activity, appId)

    private fun resumed() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun beginSession(reply: JavaScriptReplyProxy, id: String, providerId: String, model: String, title: String?, body: String?) {
        manager.beginSession(appId, taskId, providerId, model, title, body, resumed(), openIntent()) { sessionId, failure ->
            if (failure != null) fail(reply, id, failure.kind.name.lowercase(), failure.userMessage)
            else respond(reply, id, "result", """{"sessionId":${quote(sessionId ?: "")}}""")
        }
    }

    private fun start(reply: JavaScriptReplyProxy, id: String, providerId: String, model: String, instructions: String, input: String, effort: String?, title: String?, body: String?, sessionId: String?, images: List<AiImage>) {
        val reqId = try { manager.start(appId, taskId, providerId, model, instructions, input, effort, title, body, openIntent(), sessionId, images) }
        catch (e: com.wynh.appapp.ai.network.ApiFailure) { fail(reply, id, e.kind.name.lowercase(), e.userMessage); return }
        respond(reply, id, "result", quote(reqId))
        manager.event(webView, origin, """{"event":"status","id":${quote(reqId)},"data":{"status":"running"}}""")
        activity.lifecycleScope.launch {
            while (true) {
                val result = manager.result(reqId)
                if (result == null) break
                if (result.done) {
                    val event = if (result.error != null) "error" else "complete"
                    val payload = if (result.error != null) errorJson(result.errorCode ?: "service", result.error) else quote(result.text ?: "")
                    manager.event(webView, origin, """{"event":"$event","id":${quote(reqId)},"data":$payload}""")
                    break
                }
                kotlinx.coroutines.delay(250)
            }
        }
    }

    private fun respond(reply: JavaScriptReplyProxy, id: String, type: String, data: String) {
        reply.postMessage("""{"id":${quote(id)},"type":${quote(type)},"data":$data}""")
    }

    private fun fail(reply: JavaScriptReplyProxy, id: String, code: String, message: String) =
        respond(reply, id, "error", errorJson(code, message))

    private fun errorJson(code: String, message: String): String =
        """{"code":${quote(code)},"message":${quote(message)}}"""

    private fun quote(value: String): String = com.google.gson.Gson().toJson(value)
}
internal object AiOriginPolicy {
    fun allows(sourceOrigin: String, isMainFrame: Boolean, expectedOrigin: String): Boolean =
        isMainFrame && sourceOrigin == expectedOrigin
}
