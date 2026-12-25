package com.wynh.appapp.ai

import com.wynh.appapp.workspace.subappDisplayName
import android.content.Context
import androidx.annotation.VisibleForTesting
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.wynh.appapp.ai.auth.AuthFailure
import com.wynh.appapp.ai.auth.AuthRepository
import com.wynh.appapp.ai.auth.EncryptedApiKeyStore
import com.wynh.appapp.ai.auth.EncryptedCredentialStore
import com.wynh.appapp.ai.auth.IdTokenValidator
import com.wynh.appapp.ai.auth.OpenAiOAuthApi
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.ClaudeInferenceRepository
import com.wynh.appapp.ai.network.CustomEndpoint
import com.wynh.appapp.ai.network.CustomEndpointInferenceRepository
import com.wynh.appapp.ai.network.GeminiInferenceRepository
import com.wynh.appapp.ai.network.HttpGateway
import com.wynh.appapp.ai.network.OpenAiInferenceRepository
import com.wynh.appapp.ai.network.OpenRouterInferenceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

/** Isolated Android storage locations, KeyStore aliases, and GCM AADs for a single subapp. */
internal data class SubappAiStorageSpec(
    val prefsName: String,
    val directoryName: String?,
    val chatGptFile: String,
    val chatGptAlias: String,
    val chatGptAad: ByteArray,
    val openRouterFile: String,
    val openRouterAlias: String,
    val openRouterAad: ByteArray,
    val geminiFile: String,
    val geminiAlias: String,
    val geminiAad: ByteArray,
    val claudeFile: String,
    val claudeAlias: String,
    val claudeAad: ByteArray,
    val customFile: String,
    val customAlias: String,
    val customAad: ByteArray
) {
    companion object {
        private const val MAX_APP_ID_LENGTH = 128

        fun normalizeAppId(appId: String): String {
            val trimmed = appId.trim()
            require(trimmed == appId && trimmed.isNotEmpty() && trimmed.length <= MAX_APP_ID_LENGTH) {
                "Invalid subapp ID."
            }
            require(trimmed.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }) {
                "Invalid subapp ID."
            }
            return trimmed
        }

        fun forApp(appId: String, legacySingleApp: Boolean = false): SubappAiStorageSpec {
            val id = normalizeAppId(appId)
            if (legacySingleApp) {
                return SubappAiStorageSpec(
                    prefsName = "appapp_ai",
                    directoryName = null,
                    chatGptFile = "appapp-chatgpt-credentials.enc",
                    chatGptAlias = EncryptedCredentialStore.ALIAS,
                    chatGptAad = EncryptedCredentialStore.AAD,
                    openRouterFile = "appapp-openrouter-key.enc",
                    openRouterAlias = EncryptedApiKeyStore.ALIAS,
                    openRouterAad = EncryptedApiKeyStore.AAD,
                    geminiFile = "appapp-gemini-key.enc",
                    geminiAlias = EncryptedApiKeyStore.GEMINI_ALIAS,
                    geminiAad = EncryptedApiKeyStore.GEMINI_AAD,
                    claudeFile = "appapp-claude-key.enc",
                    claudeAlias = EncryptedApiKeyStore.CLAUDE_ALIAS,
                    claudeAad = EncryptedApiKeyStore.CLAUDE_AAD,
                    customFile = "appapp-custom-endpoint.enc",
                    customAlias = EncryptedApiKeyStore.CUSTOM_ALIAS,
                    customAad = EncryptedApiKeyStore.CUSTOM_AAD
                )
            }
            return SubappAiStorageSpec(
                prefsName = "appapp_ai_$id",
                directoryName = "ai/$id",
                chatGptFile = "ai/$id/chatgpt-credentials.enc",
                chatGptAlias = "appapp.ai.$id.chatgpt.v1",
                chatGptAad = "AppApp credentials v1:$id".toByteArray(Charsets.UTF_8),
                openRouterFile = "ai/$id/openrouter-key.enc",
                openRouterAlias = "appapp.ai.$id.openrouter.v1",
                openRouterAad = "AppApp OpenRouter key v1:$id".toByteArray(Charsets.UTF_8),
                geminiFile = "ai/$id/gemini-key.enc",
                geminiAlias = "appapp.ai.$id.gemini.v1",
                geminiAad = "AppApp Gemini key v1:$id".toByteArray(Charsets.UTF_8),
                claudeFile = "ai/$id/claude-key.enc",
                claudeAlias = "appapp.ai.$id.claude.v1",
                claudeAad = "AppApp Claude key v1:$id".toByteArray(Charsets.UTF_8),
                customFile = "ai/$id/custom-endpoint.enc",
                customAlias = "appapp.ai.$id.custom.v1",
                customAad = "AppApp custom endpoint v1:$id".toByteArray(Charsets.UTF_8)
            )
        }
    }
}

/** Per-subapp AI credentials, provider settings, model allowlists, and routing scope. */
class SubappAiScope internal constructor(
    app: Context,
    val appId: String,
    private val http: HttpGateway,
    parentScope: CoroutineScope,
    legacySingleApp: Boolean = false,
    initialForeground: Boolean = false,
    private val onConnectionChanged: (ExposedProvider) -> Unit,
    private val onCancelProvider: (String) -> Unit,
    private val registryOverrideProvider: (SubappAiScope) -> AiProviderRegistry? = { null }
) {
    private val scope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
    private val spec = SubappAiStorageSpec.forApp(appId, legacySingleApp)
    private val context = app.applicationContext
    private val preferences = app.getSharedPreferences(spec.prefsName, Context.MODE_PRIVATE)

    val auth = AuthRepository(
        EncryptedCredentialStore(app, spec.chatGptAlias, spec.chatGptFile, spec.chatGptAad),
        OpenAiOAuthApi(http),
        IdTokenValidator(),
        scope,
        displayName = { subappDisplayName(app, appId) }
    ).apply { setForeground(initialForeground) }
    val inference = OpenAiInferenceRepository(http, auth)

    private val keyStore = EncryptedApiKeyStore(
        app, spec.openRouterAlias, spec.openRouterFile, "OpenRouter key", spec.openRouterAad
    )
    @Volatile private var openRouterKey: String? = null
    var openRouterMessage: String? = null
        private set
    var openRouterRestoring = true
        private set
    val openRouterConnected: Boolean get() = openRouterKey != null
    val allowPaidModels: Boolean get() = preferences.getBoolean("openrouter_allow_paid", false)
    val openRouter = OpenRouterInferenceRepository(http, { openRouterKey }, { allowPaidModels }, { subappDisplayName(app, appId) })

    private val geminiStore = EncryptedApiKeyStore(
        app, spec.geminiAlias, spec.geminiFile, "Gemini key", spec.geminiAad
    )
    @Volatile private var geminiKey: String? = null
    var geminiMessage: String? = null
        private set
    var geminiRestoring = true
        private set
    val geminiConnected: Boolean get() = geminiKey != null
    val gemini = GeminiInferenceRepository(http) { geminiKey }

    private val claudeStore = EncryptedApiKeyStore(
        app, spec.claudeAlias, spec.claudeFile, "Claude key", spec.claudeAad
    )
    @Volatile private var claudeKey: String? = null
    var claudeMessage: String? = null
        private set
    var claudeRestoring = true
        private set
    val claudeConnected: Boolean get() = claudeKey != null
    val claude = ClaudeInferenceRepository(http) { claudeKey }

    private val customStore = EncryptedApiKeyStore(
        app, spec.customAlias, spec.customFile, "custom endpoints", spec.customAad
    )
    @Volatile private var customEndpointsList: List<CustomEndpoint> = emptyList()
    var customMessage: String? = null
        private set
    var customRestoring = true
        private set
    val customEndpoints: List<CustomEndpoint> get() = customEndpointsList
    fun customEndpoint(id: String): CustomEndpoint? = customEndpointsList.firstOrNull { it.providerId == id }
    val customConnected: Boolean get() = customEndpointsList.isNotEmpty()
    private val customRepos = ConcurrentHashMap<String, CustomEndpointInferenceRepository>()
    private fun customRepo(id: String) =
        customRepos.getOrPut(id) { CustomEndpointInferenceRepository(http, ::requireReachable) { customEndpoint(id) } }

    private suspend fun requireReachable(endpoint: CustomEndpoint) {
        if (!LocalNetworkAccess.restricted(context)) return
        if (withContext(Dispatchers.IO) { LocalNetworkAccess.needed(endpoint.baseUrl) }) throw LocalNetworkAccess.denied()
    }

    /** Display label for a custom endpoint; appends the host when two saved endpoints share a name. */
    fun customDisplayName(endpoint: CustomEndpoint): String {
        val base = endpoint.displayName
        val duplicate = customEndpointsList.count { it.displayName == base } > 1
        return if (duplicate) "$base (${CustomEndpoint.hostOf(endpoint.baseUrl) ?: endpoint.providerId})" else base
    }

    private val builtInProviders = listOf(
        AiProvider("chatgpt", "ChatGPT", inference) {
            auth.state.value.let { state -> state.accounts.firstOrNull { it.clientId == state.activeClientId }?.canInfer == true }
        },
        AiProvider("openrouter", "OpenRouter", openRouter) { openRouterConnected },
        AiProvider("gemini", "Gemini", gemini) { geminiConnected },
        AiProvider(ClaudeInferenceRepository.ID, ClaudeInferenceRepository.NAME, claude) { claudeConnected }
    )
    private val disconnectedCustomPlaceholder = AiProvider(
        CustomEndpoint.LEGACY_ID,
        CustomEndpoint.DEFAULT_NAME,
        customRepo(CustomEndpoint.LEGACY_ID)
    ) { false }

    private val defaultRegistry = AiProviderRegistry(
        providerList = {
            val customs = customEndpointsList.map { ep ->
                AiProvider(
                    ep.providerId,
                    { customEndpoint(ep.providerId)?.let(::customDisplayName) ?: ep.displayName },
                    customRepo(ep.providerId)
                ) { customEndpoint(ep.providerId) != null }
            }.ifEmpty { listOf(disconnectedCustomPlaceholder) }
            builtInProviders + customs
        },
        initialExposure = preferences.getString("exposure", "chatgpt")?.takeIf(AiProviderRegistry::isValidExposure) ?: "chatgpt",
        allowedModels = ::allowedModels,
        providerEnabled = ::isProviderEnabledForSubapps
    )

    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    @Volatile var registryOverride: AiProviderRegistry? = null

    val registry: AiProviderRegistry
        get() = registryOverride ?: registryOverrideProvider(this) ?: defaultRegistry

    val exposure: String get() = registry.exposure

    /** Serializes only the Settings model check; generation requests from different subapps run concurrently. */
    private val checkLock = Mutex()
    private val connectionRevision = MutableStateFlow(0L)
    val connectionChanges = connectionRevision.asStateFlow()

    private val openRouterRestore: Job
    private val geminiRestore: Job
    private val claudeRestore: Job
    private val customRestore: Job

    init {
        scope.launch { auth.state.collect { notifyConnection() } }
        openRouterRestore = scope.launch {
            try { openRouterKey = withContext(Dispatchers.IO) { keyStore.read() } }
            catch (e: Exception) { openRouterMessage = e.message }
            finally { openRouterRestoring = false; notifyConnection() }
        }
        geminiRestore = scope.launch {
            try { geminiKey = withContext(Dispatchers.IO) { geminiStore.read() } }
            catch (e: Exception) { geminiMessage = e.message }
            finally { geminiRestoring = false; notifyConnection() }
        }
        claudeRestore = scope.launch {
            try { claudeKey = withContext(Dispatchers.IO) { claudeStore.read() } }
            catch (e: Exception) { claudeMessage = e.message }
            finally { claudeRestoring = false; notifyConnection() }
        }
        customRestore = scope.launch {
            try {
                customEndpointsList = withContext(Dispatchers.IO) { customStore.read() }?.let {
                    CustomEndpoint.parseStoredList(it)
                }.orEmpty()
            } catch (e: Exception) {
                customMessage = (e as? AuthFailure)?.userMessage ?: "Saved custom endpoints could not be read."
            } finally {
                customRestoring = false
                notifyConnection()
            }
        }
    }

    /** Whether [providerId] is enabled for this app. */
    fun isProviderEnabledForSubapps(providerId: String): Boolean {
        val key = providerEnabledKey(providerId)
        if (preferences.contains(key)) return preferences.getBoolean(key, true)
        val current = preferences.getString("exposure", "chatgpt") ?: "chatgpt"
        return current == "combined" || current == providerId
    }

    /** Toggles whether [providerId] is exposed to this app and automatically updates single vs Combined exposure. */
    fun setProviderEnabledForSubapps(providerId: String, enabled: Boolean) {
        val editor = preferences.edit()
        for (p in registry.providers) {
            if (p.connected() && !preferences.contains(providerEnabledKey(p.id))) {
                editor.putBoolean(providerEnabledKey(p.id), isProviderEnabledForSubapps(p.id))
            }
        }
        editor.putBoolean(providerEnabledKey(providerId), enabled).apply()
        syncExposureFromToggles()
    }

    /** Computes exposure from enabled connected providers: 1 -> that provider, 0 or 2+ -> combined. */
    private fun syncExposureFromToggles() {
        val active = registry.providers.filter { it.connected() && isProviderEnabledForSubapps(it.id) }
        val target = if (active.size == 1) active.single().id else "combined"
        if (target != exposure) setExposure(target) else notifyConnection()
    }

    private fun providerEnabledKey(providerId: String) = "provider_enabled_$providerId"

    /** Selected model slugs in user-chosen order for [providerId], or null when all models of that provider are exposed. */
    fun allowedModels(providerId: String): List<String>? {
        val raw = preferences.getString(allowedModelsOrderKey(providerId), null)
        if (raw != null) {
            val parsed = runCatching {
                JsonParser.parseString(raw).asJsonArray
                    .mapNotNull { it.takeIf { el -> el.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty) }
                    .distinct()
            }.getOrNull()
            return parsed?.takeIf { it.isNotEmpty() }
        }
        return preferences.getStringSet(allowedModelsKey(providerId), null)?.takeIf { it.isNotEmpty() }?.toList()
    }

    /** Updates the per-provider ordered model allowlist (null or empty resets to all models) and notifies this app. */
    fun setAllowedModels(providerId: String, slugs: List<String>?) {
        val cleaned = slugs?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        val editor = preferences.edit().remove(allowedModelsKey(providerId))
        if (cleaned.isNullOrEmpty()) editor.remove(allowedModelsOrderKey(providerId))
        else editor.putString(allowedModelsOrderKey(providerId), Gson().toJson(cleaned))
        editor.apply()
        notifyConnection()
    }

    /** Fetches the full unfiltered model list of [providerId] for the Settings model picker. */
    suspend fun providerModels(providerId: String) = registry.provider(providerId).inference.models()

    private fun allowedModelsKey(providerId: String) = "allowed_models_$providerId"
    private fun allowedModelsOrderKey(providerId: String) = "allowed_models_order_$providerId"

    private fun notifyConnection(provider: ExposedProvider = registry.exposed()) {
        connectionRevision.update { it + 1 }
        onConnectionChanged(provider)
    }

    fun setExposure(value: String) {
        if (value == exposure) return
        val previous = registry.exposed()
        registry.setExposure(value)
        preferences.edit().putString("exposure", value).apply()
        notifyConnection(previous.copy(connected = false))
        notifyConnection()
    }

    fun setAllowPaid(value: Boolean) {
        preferences.edit().putBoolean("openrouter_allow_paid", value).apply()
        notifyConnection()
    }

    suspend fun saveOpenRouterKey(value: String) {
        openRouterRestore.join()
        val candidate = value.trim()
        if (candidate.isBlank() || candidate.length > 8192 || candidate.any { it.code !in 33..126 }) {
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter a valid OpenRouter API key.")
        }
        openRouter.verifyKey(candidate)
        withContext(Dispatchers.IO) { keyStore.write(candidate) }
        cancelProvider("openrouter")
        openRouterKey = candidate
        openRouterMessage = "Key verified. Available to this app."
        preferences.edit().putBoolean(providerEnabledKey("openrouter"), true).apply()
        syncExposureFromToggles()
    }

    /** Re-verifies the saved OpenRouter key without generating text. */
    suspend fun checkOpenRouter() {
        openRouterRestore.join()
        val key = openRouterKey ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add an OpenRouter key first.")
        openRouter.verifyKey(key)
    }

    suspend fun removeOpenRouterKey() {
        openRouterRestore.join()
        withContext(Dispatchers.IO) { keyStore.reset() }
        cancelProvider("openrouter")
        openRouterKey = null
        openRouterMessage = "Saved key removed. It has not been revoked at OpenRouter."
        preferences.edit().remove(providerEnabledKey("openrouter")).apply()
        syncExposureFromToggles()
    }

    suspend fun saveGeminiKey(value: String): Int {
        geminiRestore.join()
        val candidate = value.trim()
        if (!GeminiInferenceRepository.validKey(candidate)) {
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter a valid Gemini API key.")
        }
        val count = gemini.verifyKey(candidate)
        withContext(Dispatchers.IO) { geminiStore.write(candidate) }
        cancelProvider("gemini")
        geminiKey = candidate
        geminiMessage = "Key verified. Available to this app."
        preferences.edit().putBoolean(providerEnabledKey("gemini"), true).apply()
        syncExposureFromToggles()
        return count
    }

    /** Re-verifies the saved Gemini key by listing models without generating text. */
    suspend fun checkGemini(): Int {
        geminiRestore.join()
        val key = geminiKey ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Gemini API key first.")
        return gemini.verifyKey(key)
    }

    suspend fun removeGeminiKey() {
        geminiRestore.join()
        withContext(Dispatchers.IO) { geminiStore.reset() }
        cancelProvider("gemini")
        geminiKey = null
        geminiMessage = "Saved key removed. It has not been revoked in Google AI Studio."
        preferences.edit().remove(providerEnabledKey("gemini")).apply()
        syncExposureFromToggles()
    }

    suspend fun saveClaudeKey(value: String): Int {
        claudeRestore.join()
        val candidate = value.trim()
        if (!ClaudeInferenceRepository.validKey(candidate)) {
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter a valid Claude API key.")
        }
        val count = claude.verifyKey(candidate)
        withContext(Dispatchers.IO) { claudeStore.write(candidate) }
        cancelProvider(ClaudeInferenceRepository.ID)
        claudeKey = candidate
        claudeMessage = "Key verified. Available to this app."
        preferences.edit().putBoolean(providerEnabledKey(ClaudeInferenceRepository.ID), true).apply()
        syncExposureFromToggles()
        return count
    }

    /** Re-verifies the saved Claude key by listing models without generating text. */
    suspend fun checkClaude(): Int {
        claudeRestore.join()
        val key = claudeKey ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Claude API key first.")
        return claude.verifyKey(key)
    }

    suspend fun removeClaudeKey() {
        claudeRestore.join()
        withContext(Dispatchers.IO) { claudeStore.reset() }
        cancelProvider(ClaudeInferenceRepository.ID)
        claudeKey = null
        claudeMessage = "Saved key removed. It has not been revoked in the Claude Console."
        preferences.edit().remove(providerEnabledKey(ClaudeInferenceRepository.ID)).apply()
        syncExposureFromToggles()
    }

    suspend fun saveCustomEndpoint(
        url: String,
        key: String,
        alias: String? = null,
        endpointId: String? = null
    ): Pair<String, Int> {
        customRestore.join()
        val name = CustomEndpoint.normalizeAlias(alias)
        val base = CustomEndpoint.normalizeUrl(url) ?: throw CustomEndpoint.invalidUrl()
        withContext(Dispatchers.IO) { CustomEndpoint.requirePrivateIfPlain(base) }
        val existing = endpointId?.let(::customEndpoint)
        if (endpointId == null && customEndpointsList.size >= CustomEndpoint.MAX_ENDPOINTS) {
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "You can save up to ${CustomEndpoint.MAX_ENDPOINTS} custom endpoints.")
        }
        // A saved key stays with the address it was verified against; moving it needs the key typed again.
        if (existing != null && existing.baseUrl != base && key.isBlank()) {
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter the API key again to change the address.")
        }
        val apiKey = key.trim().ifEmpty { existing?.apiKey.orEmpty() }
        if (!CustomEndpoint.validKey(apiKey)) throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter a valid API key.")
        val id = existing?.providerId ?: CustomEndpoint.newId(customEndpointsList.map { it.providerId }.toSet())
        val candidate = CustomEndpoint(base, apiKey, name, id)
        val count = verifyCustom(candidate)
        val updated = if (existing != null) customEndpointsList.map { if (it.providerId == id) candidate else it }
        else customEndpointsList + candidate
        withContext(Dispatchers.IO) { customStore.write(CustomEndpoint.serializeList(updated)) }
        cancelProvider(id)
        customEndpointsList = updated
        customMessage = null
        if (existing == null) preferences.edit().putBoolean(providerEnabledKey(id), true).apply()
        syncExposureFromToggles()
        return id to count
    }

    /** Re-verifies a saved custom endpoint by listing its models. */
    suspend fun checkCustomEndpoint(endpointId: String): Int {
        customRestore.join()
        val saved = customEndpoint(endpointId) ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a custom endpoint first.")
        withContext(Dispatchers.IO) { CustomEndpoint.requirePrivateIfPlain(saved.baseUrl) }
        return verifyCustom(saved)
    }

    private suspend fun verifyCustom(candidate: CustomEndpoint): Int = try {
        CustomEndpointInferenceRepository(http, ::requireReachable) { candidate }.verify(candidate)
    } catch (e: ApiFailure) {
        throw when (e.kind) {
            ApiFailure.Kind.AUTHENTICATION -> ApiFailure(e.kind, "The service rejected this API key.")
            ApiFailure.Kind.INVALID_REQUEST -> ApiFailure(e.kind, "No model list was found at this URL. Check the base URL; it usually ends in /v1.")
            ApiFailure.Kind.INVALID_RESPONSE -> ApiFailure(e.kind, "This URL did not answer like an OpenAI-compatible API. Check the base URL; it usually ends in /v1.")
            else -> e
        }
    }

    suspend fun removeCustomEndpoint(endpointId: String) {
        customRestore.join()
        val updated = customEndpointsList.filterNot { it.providerId == endpointId }
        withContext(Dispatchers.IO) {
            if (updated.isEmpty()) customStore.reset()
            else customStore.write(CustomEndpoint.serializeList(updated))
        }
        cancelProvider(endpointId)
        customRepos.remove(endpointId)
        preferences.edit()
            .remove(allowedModelsKey(endpointId))
            .remove(allowedModelsOrderKey(endpointId))
            .remove(providerEnabledKey(endpointId))
            .apply()
        customEndpointsList = updated
        customMessage = if (updated.isEmpty()) "Custom endpoint removed. The key has not been revoked at the service." else null
        syncExposureFromToggles()
    }

    fun beginSignIn(clientId: String? = null) = auth.beginSignIn(clientId)

    fun browserRequests(block: suspend (String) -> Unit) = scope.launch(Dispatchers.IO) {
        for (url in auth.browserRequests) block(url)
    }

    suspend fun nextAuthorizationUrl(): String = withTimeout(600_000) { auth.browserRequests.receive() }

    fun cancelProvider(providerId: String) = onCancelProvider(providerId)

    suspend fun signOut(): String {
        cancelProvider("chatgpt")
        inference.clearCatalog()
        return auth.signOut()
    }

    suspend fun exposedModels(providerId: String) = registry.models(providerId)
    suspend fun models() = inference.models()
    suspend fun check(model: String) = checkLock.withLock { inference.check(model) }

    internal fun close() {
        auth.cancelSignIn()
        scope.cancel()
    }
}
