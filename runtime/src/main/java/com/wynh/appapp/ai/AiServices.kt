package com.wynh.appapp.ai

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wynh.appapp.ai.auth.AuthPhase
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.ClaudeInferenceRepository
import com.wynh.appapp.ai.network.CustomEndpoint
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.runtime.R
import kotlinx.coroutines.launch

/**
 * What a subapp page may do with its own AI services through `ai.services`, so the page can draw the
 * whole settings UI itself. Everything is scoped to [appId] (the page never names an app) and nothing
 * returned or accepted is a secret: credentials are typed in [AiCredentialSheet] and ChatGPT signs in
 * through the system browser. Turning on paid OpenRouter models needs a native confirmation.
 */
class AiServices(
    private val activity: ComponentActivity,
    private val appId: String,
    private val manager: AppAiManager
) {
    private val ai: SubappAiScope get() = manager.forApp(appId)

    private fun kindOf(providerId: String) = if (CustomEndpoint.isCustomProviderId(providerId) || providerId == AiCredentialSheet.NEW_CUSTOM) "custom" else providerId
    private fun allowedKind(kind: String) = activity.runtimeHost?.allowedAiProviders(appId)?.let { kind in it } ?: true

    fun list(): JsonObject {
        val scope = ai
        val services = JsonArray()
        if (allowedKind("chatgpt")) services.add(chatGpt(scope))
        if (allowedKind("openrouter")) services.add(keyProvider(scope, "openrouter", "OpenRouter", scope.openRouterConnected, scope.openRouterRestoring).apply {
            addProperty("allowPaid", scope.allowPaidModels)
        })
        if (allowedKind("gemini")) services.add(keyProvider(scope, "gemini", "Gemini", scope.geminiConnected, scope.geminiRestoring))
        if (allowedKind(ClaudeInferenceRepository.ID)) services.add(keyProvider(scope, ClaudeInferenceRepository.ID, "Claude", scope.claudeConnected, scope.claudeRestoring))
        if (allowedKind("custom")) scope.customEndpoints.forEach { endpoint ->
            services.add(base(scope, endpoint.providerId, scope.customDisplayName(endpoint), "custom", "connected").apply {
                addProperty("url", endpoint.baseUrl)
            })
        }
        return JsonObject().apply {
            add("services", services)
            addProperty("maxCustomEndpoints", if (allowedKind("custom")) CustomEndpoint.MAX_ENDPOINTS else 0)
        }
    }

    private fun base(scope: SubappAiScope, id: String, name: String, kind: String, status: String) = JsonObject().apply {
        addProperty("id", id)
        addProperty("name", name)
        addProperty("kind", kind)
        addProperty("status", status)
        val connected = status == "connected"
        addProperty("connected", connected)
        addProperty("enabled", connected && scope.isProviderEnabledForSubapps(id))
        scope.allowedModels(id)?.let { slugs -> add("models", JsonArray().also { a -> slugs.forEach(a::add) }) }
    }

    private fun keyProvider(scope: SubappAiScope, id: String, name: String, connected: Boolean, restoring: Boolean) =
        base(scope, id, name, id, if (connected) "connected" else if (restoring) "restoring" else "not_connected").apply {
            // Where the user creates a key, for the page's own key form (`saveKey`).
            KEY_PAGES[id]?.let { addProperty("keyUrl", it) }
        }

    private companion object {
        val KEY_PAGES = mapOf(
            "openrouter" to "https://openrouter.ai/settings/keys",
            "gemini" to "https://aistudio.google.com/apikey",
            ClaudeInferenceRepository.ID to "https://platform.claude.com/settings/keys",
        )
    }

    private fun chatGpt(scope: SubappAiScope): JsonObject {
        val state = scope.auth.state.value
        val active = state.accounts.firstOrNull { it.clientId == state.activeClientId }
        val status = when {
            state.phase == AuthPhase.RESTORING -> "restoring"
            state.phase != AuthPhase.IDLE -> "connecting"
            active?.canInfer == true -> "connected"
            active?.signedIn == true -> "unavailable"
            active != null -> "signin_required"
            else -> "not_connected"
        }
        return base(scope, "chatgpt", "ChatGPT", "chatgpt", status)
    }

    private fun isKnown(scope: SubappAiScope, providerId: String) = allowedKind(kindOf(providerId)) && isSaved(scope, providerId)

    private fun isSaved(scope: SubappAiScope, providerId: String) =
        providerId == "chatgpt" || providerId == "openrouter" || providerId == "gemini" ||
            providerId == ClaudeInferenceRepository.ID || scope.customEndpoint(providerId) != null

    private fun visible() = activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
        !activity.isFinishing && !activity.isDestroyed

    /** Returns null when started, or an error code. Completion is announced by the usual connection event. */
    fun connect(providerId: String): String? {
        val scope = ai
        if (!visible()) return "not_visible"
        val name = SubappGrants.displayName(activity, appId)
        return when {
            providerId == "chatgpt" -> { signIn(scope); null }
            providerId == AiCredentialSheet.NEW_CUSTOM && allowedKind("custom") || isKnown(scope, providerId) ->
                if (AiCredentialSheet.show(activity, scope, name, providerId)) null else "busy"
            else -> "unknown_provider"
        }
    }

    private fun signIn(scope: SubappAiScope) {
        val state = scope.auth.state.value
        val current = state.accounts.firstOrNull { it.clientId == state.activeClientId } ?: state.accounts.singleOrNull()
        scope.beginSignIn(current?.clientId)
        activity.lifecycleScope.launch {
            try {
                val url = scope.nextAuthorizationUrl()
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                // The auth state carries the failure message; the page refreshes its list from the event.
            }
        }
    }

    /**
     * Verifies [key] with the provider and stores it encrypted for this app only, from the page's own form
     * (`ai.services.saveKey`, level 14). [providerId] is "openrouter", "gemini", "claude", an existing custom
     * endpoint, or [AiCredentialSheet.NEW_CUSTOM] with [url]. An existing custom endpoint's address changes
     * only together with a new key ([SubappAiScope.saveCustomEndpoint] enforces that). Returns the provider id;
     * throws [ApiFailure] whose lower-cased kind is the error code, or [KeyRefusal] for the form's own checks.
     */
    suspend fun saveKey(providerId: String, key: String, url: String?, name: String?): String {
        val scope = ai
        val trimmed = key.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096) throw KeyRefusal("empty_key", "Enter the API key.")
        val id = when {
            providerId == "openrouter" && allowedKind("openrouter") -> { scope.saveOpenRouterKey(trimmed); providerId }
            providerId == "gemini" && allowedKind("gemini") -> { scope.saveGeminiKey(trimmed); providerId }
            providerId == ClaudeInferenceRepository.ID && allowedKind(providerId) -> { scope.saveClaudeKey(trimmed); providerId }
            (providerId == AiCredentialSheet.NEW_CUSTOM || CustomEndpoint.isCustomProviderId(providerId)) && allowedKind("custom") -> {
                val existing = if (providerId == AiCredentialSheet.NEW_CUSTOM) null else scope.customEndpoint(providerId)
                    ?: throw KeyRefusal("unknown_provider", "Unknown AI provider.")
                val address = url?.trim().takeUnless { it.isNullOrEmpty() } ?: existing?.baseUrl
                if (address == null || address.length > 2048 || CustomEndpoint.normalizeUrl(address) == null) throw KeyRefusal("invalid_url", "Enter the server address, ending in /v1.")
                if (existing == null && scope.customEndpoints.size >= CustomEndpoint.MAX_ENDPOINTS) throw KeyRefusal("too_many", "No more custom endpoints can be added.")
                scope.saveCustomEndpoint(address, trimmed, alias = name?.take(60), endpointId = existing?.providerId).first
            }
            else -> throw KeyRefusal("unknown_provider", "Unknown AI provider.")
        }
        if (!scope.registry.exposed().connected) scope.setExposure(id)
        return id
    }

    /** A key the page's form must correct before anything is sent: [code] is what the page words itself. */
    class KeyRefusal(val code: String, message: String) : Exception(message)

    fun setEnabled(providerId: String, enabled: Boolean): String? {
        val scope = ai
        if (!isKnown(scope, providerId)) return "unknown_provider"
        scope.setProviderEnabledForSubapps(providerId, enabled)
        return null
    }

    /** [slugs] null restores "all models". */
    fun setModels(providerId: String, slugs: List<String>?): String? {
        val scope = ai
        if (!isKnown(scope, providerId)) return "unknown_provider"
        scope.setAllowedModels(providerId, slugs)
        return null
    }

    /**
     * Turning paid models off applies at once. Turning them on asks natively first, unless the app manages its
     * own permissions ([SubappGrants.managesOwnPermissions]): then the page has asked the user itself.
     */
    fun setAllowPaid(allow: Boolean): String? {
        val scope = ai
        if (!allow || SubappGrants.managesOwnPermissions(activity, appId)) { scope.setAllowPaid(allow); return null }
        if (!visible()) return "not_visible"
        val name = SubappGrants.displayName(activity, appId)
        val ui = SubappGrants.uiContext(activity)
        MaterialAlertDialogBuilder(ui)
            .setTitle(ui.getString(R.string.ai_paid_title, name))
            .setMessage(ui.getString(R.string.ai_paid_message, name))
            .setPositiveButton(R.string.permission_allow) { _, _ -> scope.setAllowPaid(true) }
            .setNegativeButton(R.string.permission_deny, null)
            .show()
        return null
    }

    suspend fun disconnect(providerId: String): String? {
        val scope = ai
        if (!isKnown(scope, providerId)) return "unknown_provider"
        when (providerId) {
            "chatgpt" -> scope.signOut()
            "openrouter" -> scope.removeOpenRouterKey()
            "gemini" -> scope.removeGeminiKey()
            ClaudeInferenceRepository.ID -> scope.removeClaudeKey()
            else -> scope.removeCustomEndpoint(providerId)
        }
        return null
    }

    /** Every model the provider offers, so the page can offer a selection; [list] reports the chosen ones. */
    suspend fun models(providerId: String): JsonObject {
        val scope = ai
        if (!isKnown(scope, providerId)) throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Unknown AI provider.")
        val array = JsonArray()
        scope.providerModels(providerId).forEach { m ->
            array.add(JsonObject().apply {
                addProperty("id", m.slug)
                addProperty("name", m.displayName)
                add("reasoningLevels", JsonArray().also { a -> m.reasoningLevels.forEach(a::add) })
                m.images?.let { addProperty("images", it) }
            })
        }
        return JsonObject().apply { add("models", array) }
    }
}
