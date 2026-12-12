package com.wynh.appapp.ai

import androidx.annotation.VisibleForTesting
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.wynh.appapp.ai.network.ApiFailure
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import com.wynh.appapp.ai.auth.AuthRepository
import com.wynh.appapp.ai.auth.EncryptedApiKeyStore
import com.wynh.appapp.ai.network.ClaudeInferenceRepository
import com.wynh.appapp.ai.network.CustomEndpoint
import com.wynh.appapp.ai.network.CustomEndpointInferenceRepository
import com.wynh.appapp.ai.network.GeminiInferenceRepository
import com.wynh.appapp.ai.network.OpenRouterInferenceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import com.wynh.appapp.ai.auth.EncryptedCredentialStore
import com.wynh.appapp.ai.auth.IdTokenValidator
import com.wynh.appapp.ai.auth.OpenAiOAuthApi
import com.wynh.appapp.ai.network.HttpGateway
import com.wynh.appapp.ai.network.OpenAiInferenceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/** Process-wide provider routing, connection and native request owner. */
class AppAiManager(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val http = HttpGateway()
    /** The largest answer this host accepts, in UTF-16 units; derived from the heap, at least [HttpGateway.MIN_OUTPUT_UNITS]. */
    val maxOutputUnits: Int get() = http.maxOutputUnits
    val auth = AuthRepository(EncryptedCredentialStore(app), OpenAiOAuthApi(http), IdTokenValidator(), scope)
    val inference = OpenAiInferenceRepository(http, auth)
    private val preferences = app.getSharedPreferences("appapp_ai", Context.MODE_PRIVATE)
    private val keyStore = EncryptedApiKeyStore(app)
    @Volatile private var openRouterKey: String? = null
    var openRouterMessage: String? = null
        private set
    var openRouterRestoring = true
        private set
    val openRouterConnected: Boolean get() = openRouterKey != null
    val allowPaidModels: Boolean get() = preferences.getBoolean("openrouter_allow_paid", false)
    val openRouter = OpenRouterInferenceRepository(http, { openRouterKey }, { allowPaidModels })
    private val geminiStore = EncryptedApiKeyStore(app, EncryptedApiKeyStore.GEMINI_ALIAS, "appapp-gemini-key.enc",
        "Gemini key", EncryptedApiKeyStore.GEMINI_AAD)
    @Volatile private var geminiKey: String? = null
    var geminiMessage: String? = null
        private set
    var geminiRestoring = true
        private set
    val geminiConnected: Boolean get() = geminiKey != null
    val gemini = GeminiInferenceRepository(http) { geminiKey }
    private val claudeStore = EncryptedApiKeyStore(app, EncryptedApiKeyStore.CLAUDE_ALIAS, "appapp-claude-key.enc",
        "Claude key", EncryptedApiKeyStore.CLAUDE_AAD)
    @Volatile private var claudeKey: String? = null
    var claudeMessage: String? = null
        private set
    var claudeRestoring = true
        private set
    val claudeConnected: Boolean get() = claudeKey != null
    val claude = ClaudeInferenceRepository(http) { claudeKey }
    private val customStore = EncryptedApiKeyStore(app, EncryptedApiKeyStore.CUSTOM_ALIAS, "appapp-custom-endpoint.enc",
        "custom endpoints", EncryptedApiKeyStore.CUSTOM_AAD)
    @Volatile private var customEndpointsList: List<CustomEndpoint> = emptyList()
    var customMessage: String? = null
        private set
    var customRestoring = true
        private set
    val customEndpoints: List<CustomEndpoint> get() = customEndpointsList
    fun customEndpoint(id: String): CustomEndpoint? = customEndpointsList.firstOrNull { it.providerId == id }
    val customConnected: Boolean get() = customEndpointsList.isNotEmpty()
    private val customRepos = ConcurrentHashMap<String, CustomEndpointInferenceRepository>()
    private fun customRepo(id: String) = customRepos.getOrPut(id) { CustomEndpointInferenceRepository(http) { customEndpoint(id) } }
    /** Display label for a custom endpoint; appends the host when two saved endpoints share a name. */
    fun customDisplayName(endpoint: CustomEndpoint): String {
        val base = endpoint.displayName
        val duplicate = customEndpointsList.count { it.displayName == base } > 1
        return if (duplicate) "$base (${CustomEndpoint.hostOf(endpoint.baseUrl) ?: endpoint.providerId})" else base
    }
    private val builtInProviders = listOf(
        AiProvider("chatgpt", "ChatGPT", inference) { auth.state.value.let { state -> state.accounts.firstOrNull { it.clientId == state.activeClientId }?.canInfer == true } },
        AiProvider("openrouter", "OpenRouter", openRouter) { openRouterConnected },
        AiProvider("gemini", "Gemini", gemini) { geminiConnected },
        AiProvider(ClaudeInferenceRepository.ID, ClaudeInferenceRepository.NAME, claude) { claudeConnected }
    )
    private val disconnectedCustomPlaceholder = AiProvider(CustomEndpoint.LEGACY_ID, CustomEndpoint.DEFAULT_NAME, customRepo(CustomEndpoint.LEGACY_ID)) { false }
    val registry = AiProviderRegistry({
        val customs = customEndpointsList.map { ep ->
            AiProvider(ep.providerId, { customEndpoint(ep.providerId)?.let(::customDisplayName) ?: ep.displayName },
                customRepo(ep.providerId)) { customEndpoint(ep.providerId) != null }
        }.ifEmpty { listOf(disconnectedCustomPlaceholder) }
        builtInProviders + customs
    }, preferences.getString("exposure", "chatgpt")?.takeIf(AiProviderRegistry::isValidExposure) ?: "chatgpt",
        ::allowedModels, ::isProviderEnabledForSubapps)
    val exposure: String get() = registry.exposure

    /** Whether [providerId] is enabled for subapps. Defaults to matching the prior exposure setting on upgrade. */
    fun isProviderEnabledForSubapps(providerId: String): Boolean {
        val key = providerEnabledKey(providerId)
        if (preferences.contains(key)) return preferences.getBoolean(key, true)
        val current = preferences.getString("exposure", "chatgpt") ?: "chatgpt"
        return current == "combined" || current == providerId
    }

    /** Toggles whether [providerId] is exposed to subapps and automatically updates single vs Combined exposure. */
    fun setProviderEnabledForSubapps(providerId: String, enabled: Boolean) {
        val editor = preferences.edit()
        // Materialize current defaults for connected providers before changing one so others keep their state.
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
        if (target != exposure) setExposure(target) else broadcastConnection()
    }

    private fun providerEnabledKey(providerId: String) = "provider_enabled_$providerId"

    /** Selected model slugs in user-chosen order for [providerId], or null when all models of that provider are exposed. */
    fun allowedModels(providerId: String): List<String>? {
        val raw = preferences.getString(allowedModelsOrderKey(providerId), null)
        if (raw != null) {
            val parsed = runCatching {
                com.google.gson.JsonParser.parseString(raw).asJsonArray
                    .mapNotNull { it.takeIf { el -> el.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty) }
                    .distinct()
            }.getOrNull()
            return parsed?.takeIf { it.isNotEmpty() }
        }
        return preferences.getStringSet(allowedModelsKey(providerId), null)?.takeIf { it.isNotEmpty() }?.toList()
    }

    /** Updates the per-provider ordered model allowlist (null or empty resets to all models) and notifies subapps. */
    fun setAllowedModels(providerId: String, slugs: List<String>?) {
        val cleaned = slugs?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        val editor = preferences.edit().remove(allowedModelsKey(providerId))
        if (cleaned.isNullOrEmpty()) editor.remove(allowedModelsOrderKey(providerId))
        else editor.putString(allowedModelsOrderKey(providerId), com.google.gson.Gson().toJson(cleaned))
        editor.apply()
        broadcastConnection()
    }

    /** Fetches the full unfiltered model list of [providerId] for the Settings model picker. */
    suspend fun providerModels(providerId: String) = registry.provider(providerId).inference.models()

    private fun allowedModelsKey(providerId: String) = "allowed_models_$providerId"
    private fun allowedModelsOrderKey(providerId: String) = "allowed_models_order_$providerId"
    /** Serializes only the Settings model check; generation requests from different subapps run concurrently. */
    private val checkLock = Mutex()
    private val connectionRevision = MutableStateFlow(0L)
    val connectionChanges = connectionRevision.asStateFlow()

    private val notificationIds = java.util.concurrent.atomic.AtomicInteger()
    private val ledger = AiRequestLedger()
    private val requests = ledger.results
    private val jobs = ledger.owners
    private val webViews = ConcurrentHashMap<String, MutableList<Pair<WeakReference<WebView>, String>>>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val leases = AiLeaseTable(android.os.SystemClock::elapsedRealtime)

    init {
        scope.launch { auth.state.collect { broadcastConnection() } }
        scope.launch {
            try { openRouterKey = withContext(Dispatchers.IO) { keyStore.read() } }
            catch (e: Exception) { openRouterMessage = e.message }
            finally { openRouterRestoring = false; broadcastConnection() }
        }
        scope.launch {
            try { geminiKey = withContext(Dispatchers.IO) { geminiStore.read() } }
            catch (e: Exception) { geminiMessage = e.message }
            finally { geminiRestoring = false; broadcastConnection() }
        }
        scope.launch {
            try { claudeKey = withContext(Dispatchers.IO) { claudeStore.read() } }
            catch (e: Exception) { claudeMessage = e.message }
            finally { claudeRestoring = false; broadcastConnection() }
        }
        scope.launch {
            try {
                customEndpointsList = withContext(Dispatchers.IO) { customStore.read() }?.let {
                    CustomEndpoint.parseStoredList(it)
                }.orEmpty()
            } catch (e: Exception) { customMessage = (e as? com.wynh.appapp.ai.auth.AuthFailure)?.userMessage ?: "Saved custom endpoints could not be read." }
            finally { customRestoring = false; broadcastConnection() }
        }
    }

    private fun connectionMessage(provider: ExposedProvider): String =
        com.google.gson.Gson().toJson(mapOf("event" to "connection", "data" to mapOf("providerId" to provider.id, "connected" to provider.connected)))

    private fun broadcastConnection(provider: ExposedProvider = registry.exposed()) {
        connectionRevision.update { it + 1 }
        val message = connectionMessage(provider)
        webViews.forEach { (_, views) -> synchronized(views) {
            views.removeAll { ref ->
                val view = ref.first.get() ?: return@removeAll true
                event(view, ref.second, message)
                false
            }
        } }
    }

    fun setExposure(value: String) {
        if (value == exposure) return
        val previous = registry.exposed()
        registry.setExposure(value)
        preferences.edit().putString("exposure", value).apply()
        broadcastConnection(previous.copy(connected = false))
        broadcastConnection()
    }

    fun setAllowPaid(value: Boolean) {
        preferences.edit().putBoolean("openrouter_allow_paid", value).apply()
        broadcastConnection()
    }

    suspend fun saveOpenRouterKey(value: String) {
        val candidate = value.trim()
        if (candidate.isBlank() || candidate.length > 8192 || candidate.any { it.code !in 33..126 })
            throw com.wynh.appapp.ai.network.ApiFailure(com.wynh.appapp.ai.network.ApiFailure.Kind.INVALID_REQUEST, "Enter a valid OpenRouter API key.")
        openRouter.verifyKey(candidate)
        withContext(Dispatchers.IO) { keyStore.write(candidate) }
        cancelProvider("openrouter")
        openRouterKey = candidate
        openRouterMessage = "Key verified. Available to subapps."
        preferences.edit().putBoolean(providerEnabledKey("openrouter"), true).apply()
        syncExposureFromToggles()
    }

    /** Re-verifies the saved OpenRouter key without generating text. */
    suspend fun checkOpenRouter() {
        val key = openRouterKey ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add an OpenRouter key first.")
        openRouter.verifyKey(key)
    }

    suspend fun removeOpenRouterKey() {
        withContext(Dispatchers.IO) { keyStore.reset() }
        cancelProvider("openrouter")
        openRouterKey = null
        openRouterMessage = "Saved key removed. It has not been revoked at OpenRouter."
        preferences.edit().remove(providerEnabledKey("openrouter")).apply()
        syncExposureFromToggles()
    }

    suspend fun saveGeminiKey(value: String): Int {
        val candidate = value.trim()
        if (!GeminiInferenceRepository.validKey(candidate))
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter a valid Gemini API key.")
        val count = gemini.verifyKey(candidate)
        withContext(Dispatchers.IO) { geminiStore.write(candidate) }
        cancelProvider("gemini")
        geminiKey = candidate
        geminiMessage = "Key verified. Available to subapps."
        preferences.edit().putBoolean(providerEnabledKey("gemini"), true).apply()
        syncExposureFromToggles()
        return count
    }

    /** Re-verifies the saved Gemini key by listing models without generating text. */
    suspend fun checkGemini(): Int {
        val key = geminiKey ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Gemini API key first.")
        return gemini.verifyKey(key)
    }

    suspend fun removeGeminiKey() {
        withContext(Dispatchers.IO) { geminiStore.reset() }
        cancelProvider("gemini")
        geminiKey = null
        geminiMessage = "Saved key removed. It has not been revoked in Google AI Studio."
        preferences.edit().remove(providerEnabledKey("gemini")).apply()
        syncExposureFromToggles()
    }

    suspend fun saveClaudeKey(value: String): Int {
        val candidate = value.trim()
        if (!ClaudeInferenceRepository.validKey(candidate))
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Enter a valid Claude API key.")
        val count = claude.verifyKey(candidate)
        withContext(Dispatchers.IO) { claudeStore.write(candidate) }
        cancelProvider(ClaudeInferenceRepository.ID)
        claudeKey = candidate
        claudeMessage = "Key verified. Available to subapps."
        preferences.edit().putBoolean(providerEnabledKey(ClaudeInferenceRepository.ID), true).apply()
        syncExposureFromToggles()
        return count
    }

    /** Re-verifies the saved Claude key by listing models without generating text. */
    suspend fun checkClaude(): Int {
        val key = claudeKey ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Claude API key first.")
        return claude.verifyKey(key)
    }

    suspend fun removeClaudeKey() {
        withContext(Dispatchers.IO) { claudeStore.reset() }
        cancelProvider(ClaudeInferenceRepository.ID)
        claudeKey = null
        claudeMessage = "Saved key removed. It has not been revoked in the Claude Console."
        preferences.edit().remove(providerEnabledKey(ClaudeInferenceRepository.ID)).apply()
        syncExposureFromToggles()
    }

    suspend fun saveCustomEndpoint(url: String, key: String, alias: String? = null, endpointId: String? = null): Pair<String, Int> {
        val name = CustomEndpoint.normalizeAlias(alias)
        val base = CustomEndpoint.normalizeUrl(url) ?: throw CustomEndpoint.invalidUrl()
        withContext(Dispatchers.IO) { CustomEndpoint.requirePrivateIfPlain(base) }
        val existing = endpointId?.let(::customEndpoint)
        if (endpointId == null && customEndpointsList.size >= CustomEndpoint.MAX_ENDPOINTS)
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "You can save up to ${CustomEndpoint.MAX_ENDPOINTS} custom endpoints.")
        // Editing a saved endpoint may leave the key empty to keep the current one.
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
        val saved = customEndpoint(endpointId) ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a custom endpoint first.")
        withContext(Dispatchers.IO) { CustomEndpoint.requirePrivateIfPlain(saved.baseUrl) }
        return verifyCustom(saved)
    }

    /** Setup-time wording: the generic request errors talk about models, but here the URL or key is what is wrong. */
    private suspend fun verifyCustom(candidate: CustomEndpoint): Int = try {
        CustomEndpointInferenceRepository(http) { candidate }.verify(candidate)
    } catch (e: ApiFailure) {
        throw when (e.kind) {
            ApiFailure.Kind.AUTHENTICATION -> ApiFailure(e.kind, "The service rejected this API key.")
            ApiFailure.Kind.INVALID_REQUEST -> ApiFailure(e.kind, "No model list was found at this URL. Check the base URL; it usually ends in /v1.")
            ApiFailure.Kind.INVALID_RESPONSE -> ApiFailure(e.kind, "This URL did not answer like an OpenAI-compatible API. Check the base URL; it usually ends in /v1.")
            else -> e
        }
    }

    suspend fun removeCustomEndpoint(endpointId: String) {
        val updated = customEndpointsList.filterNot { it.providerId == endpointId }
        withContext(Dispatchers.IO) {
            if (updated.isEmpty()) customStore.reset()
            else customStore.write(CustomEndpoint.serializeList(updated))
        }
        cancelProvider(endpointId)
        customRepos.remove(endpointId)
        preferences.edit().remove(allowedModelsKey(endpointId)).remove(allowedModelsOrderKey(endpointId)).remove(providerEnabledKey(endpointId)).apply()
        customEndpointsList = updated
        customMessage = if (updated.isEmpty()) "Custom endpoint removed. The key has not been revoked at the service." else null
        syncExposureFromToggles()
    }

    fun observe(appId: String, webView: WebView, origin: String) {
        val views = webViews.getOrPut(appId) { mutableListOf() }
        synchronized(views) { views.add(WeakReference(webView) to origin) }
        event(webView, origin, connectionMessage(registry.exposed()))
    }

    fun event(webView: WebView, origin: String, message: String) {
        runCatching { WebViewCompat.postWebMessage(webView, WebMessageCompat(message), Uri.parse(origin)) }
    }

    fun beginSignIn(clientId: String? = null) = auth.beginSignIn(clientId)

    fun browserRequests(block: suspend (String) -> Unit) = scope.launch(Dispatchers.IO) {
        for (url in auth.browserRequests) block(url)
    }

    suspend fun nextAuthorizationUrl(): String = withTimeout(600_000) { auth.browserRequests.receive() }

    fun start(
        appId: String, taskId: Int, providerId: String, model: String, instructions: String, input: String, effort: String?,
        title: String? = null, body: String? = null, openIntent: Intent? = null, sessionId: String? = null
    ): String {
        if (com.wynh.appapp.workspace.WorkspaceOperations.isBusy(java.io.File(app.filesDir, "subapps/$appId/workspace")))
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "The app workspace is being changed. Try again after it finishes.")
        val route = registry.route(providerId, model)
        // Defense in depth: the web bridge asks first, but nothing generates without the grant.
        if (!com.wynh.appapp.grants.SubappGrants.isGranted(app, appId, com.wynh.appapp.grants.SubappCapability.AI))
            throw ApiFailure(ApiFailure.Kind.PERMISSION, "AI is not allowed for this app. Allow it when asked, or in the library: app menu → Permissions.")
        val lease = sessionId?.let { liveLease(appId, taskId, it) }
        val id = UUID.randomUUID().toString()
        val presentation = AiPresentation(
            notificationId = lease?.notificationId ?: nextNotificationId(),
            title = AiNotificationCopy.title(title), body = AiNotificationCopy.body(body),
            appName = com.wynh.appapp.grants.SubappGrants.displayName(app, appId), open = openIntent)
        ledger.begin(id, AiRequestOwner(appId, taskId, route.provider.id, Job(), presentation, lease?.id))
        val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                try {
                    val result = kotlinx.coroutines.withTimeoutOrNull(timings.generationMs) {
                        route.provider.inference.generate(route.model, instructions, input, effort)
                    } ?: throw ApiFailure(ApiFailure.Kind.TIMEOUT, "The request ran longer than ${duration(timings.generationMs)} and was stopped.")
                    ledger.finish(AiRequestResult(id, text = result, done = true))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val code = when (e) {
                        is com.wynh.appapp.ai.network.ApiFailure -> e.kind.name.lowercase()
                        is com.wynh.appapp.ai.auth.AuthFailure -> "authentication"
                        else -> "service"
                    }
                    ledger.finish(AiRequestResult(id, error = e.message ?: "The request failed.", errorCode = code, done = true))
                }
            } finally { main.post { changed() } }
        }
        ledger.bind(id, job)
        // The provider is called only after the service is confirmed in the foreground.
        withForeground(
            ready = { if (ledger.results[id]?.done == false) job.start(); changed() },
            denied = { reason ->
                ledger.fail(id, SessionEnd.DENIED.code, "Android could not start background work ($reason).")
                if (lease != null) endLease(appId, SessionEnd.DENIED)
                changed()
            })
        return id
    }

    fun result(id: String): AiRequestResult? = requests[id]
    fun owner(id: String): Int? = jobs[id]?.taskId
    fun ownedByApp(id: String, appId: String): Boolean = jobs[id]?.appId == appId
    fun hasRequest(appId: String): Boolean = ledger.hasRequest(appId)
    fun activeRequestCount(): Int = ledger.activeRequestCount()
    internal fun unfinishedRequests(): List<Pair<String, AiRequestOwner>> = ledger.unfinished()

    /** One notification per app: its running request, or its session while no request runs. */
    internal fun notificationSources(): List<Pair<AiNotificationEntry, AiPresentation>> {
        val running = ledger.unfinished()
        val busy = running.map { it.second.appId }.toSet()
        // A leased request's Cancel names its session, which stays valid across stage gaps; an action from an
        // ended or replaced session finds no live session and does nothing. Legacy requests stay request-scoped.
        return running.map { (id, o) -> AiNotificationEntry(o.sessionId?.let { LEASE_PREFIX + it } ?: id, o.presentation.notificationId) to o.presentation } +
            leases.all().filter { it.appId !in busy }.map { AiNotificationEntry(LEASE_PREFIX + it.id, it.notificationId) to it.presentation }
    }

    /** Notification Cancel action: acts on exactly this request or session and ignores stale IDs. */
    fun cancelFromNotification(key: String): Boolean {
        if (key.startsWith(LEASE_PREFIX)) {
            val lease = leases.byId(key.removePrefix(LEASE_PREFIX)) ?: return false
            endLease(lease.appId, SessionEnd.CANCELLED); changed(); return true
        }
        if (requests[key]?.done != false) return false
        val session = jobs[key]?.sessionId
        if (session != null) {
            // Cancel aborts the whole operation: later starts under the session fail without a provider call.
            val lease = leases.byId(session)
            if (lease != null) { endLease(lease.appId, SessionEnd.CANCELLED); changed(); return true }
        }
        cancel(key)
        return true
    }
    fun cancel(id: String) {
        ledger.cancel(id)
        changed()
    }
    fun acknowledge(id: String) { ledger.acknowledge(id) }
    fun cancelTask(taskId: Int) {
        releaseTask(taskId)
        jobs.filterValues { it.taskId == taskId }.keys.toList().forEach(::cancel)
    }
    /** Final cleanup: ends every session and cancels every request. */
    fun cancelAll() {
        leases.all().forEach { endLease(it.appId, SessionEnd.RELEASED); leases.forget(it.appId) }
        jobs.keys.toList().forEach(::cancel)
        changed()
    }
    /**
     * Cancels running requests of [appId] and ends its session, even when idle, but keeps completed
     * results available for saving. Used when the AI grant is revoked.
     */
    fun cancelUnfinished(appId: String) {
        endLease(appId, SessionEnd.CANCELLED)
        jobs.filter { (id, owner) -> owner.appId == appId && requests[id]?.done == false }.keys.toList().forEach(::cancel)
        changed()
    }
    fun cancelApp(appId: String) {
        endLease(appId, SessionEnd.RELEASED); leases.forget(appId)
        jobs.filterValues { it.appId == appId }.keys.toList().forEach(::cancel)
        changed()
    }

    // ---- Operation sessions -------------------------------------------------------------------

    /** Hooks for tests; production uses the defaults. */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    class Timings(
        val idleMs: Long = AiLeaseTable.IDLE_MS, val maxMs: Long = AiLeaseTable.MAX_MS, val handshakeMs: Long = HANDSHAKE_MS,
        /** One generation's ceiling, equal to the session cap, so a request without a session has the same bound. */
        val generationMs: Long = AiLeaseTable.MAX_MS
    )
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    var timings = Timings()
        set(value) { field = value; leases.idleMs = value.idleMs; leases.maxMs = value.maxMs }
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun interface ForegroundStarter { fun start(epoch: Long) }
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    var foregroundStarter = ForegroundStarter { epoch ->
        ContextCompat.startForegroundService(app, Intent(app, AiRequestService::class.java).putExtra(AiRequestService.EXTRA_EPOCH, epoch))
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun isSessionLive(appId: String, taskId: Int, sessionId: String): Boolean =
        leases.lookup(appId, taskId, sessionId) is LeaseLookup.Live

    /** The epoch of the latest service start request, for tests that simulate later foreground loss. */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    val foregroundEpoch: Long get() = handshake.epoch

    private fun duration(ms: Long): String = if (ms >= 60_000) "${ms / 60_000} minutes" else "${ms / 1000} seconds"

    private fun nextNotificationId() = AiRequestService.NOTIFICATION_BASE + notificationIds.getAndUpdate { (it + 1) % AiRequestService.NOTIFICATION_SPAN }

    private fun liveLease(appId: String, taskId: Int, sessionId: String): AiLease = when (val found = leases.lookup(appId, taskId, sessionId)) {
        is LeaseLookup.Live -> found.lease
        is LeaseLookup.Ended -> throw ApiFailure(found.reason.kind, found.reason.message)
        LeaseLookup.Unknown -> throw ApiFailure(ApiFailure.Kind.NOT_FOUND, "Session not found.")
    }

    /**
     * Opens an operation session: a bounded hold on the foreground service, begun while the owning
     * activity is [resumed]. It never calls a provider. A running request of the same task is
     * adopted, never discarded or reissued. Main thread only; [done] receives the session id, or the failure.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun beginSession(
        appId: String, taskId: Int, providerId: String, model: String, title: String?, body: String?,
        resumed: Boolean, openIntent: Intent?, done: (String?, ApiFailure?) -> Unit
    ) {
        try {
            if (com.wynh.appapp.workspace.WorkspaceOperations.isBusy(java.io.File(app.filesDir, "subapps/$appId/workspace")))
                throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "The app workspace is being changed. Try again after it finishes.")
            registry.route(providerId, model)
            if (!com.wynh.appapp.grants.SubappGrants.isGranted(app, appId, com.wynh.appapp.grants.SubappCapability.AI))
                throw ApiFailure(ApiFailure.Kind.PERMISSION, "AI is not allowed for this app. Allow it when asked, or in the library: app menu → Permissions.")
            if (!resumed) throw ApiFailure(ApiFailure.Kind.BACKGROUND_SERVICE, "Background work can only be started while the app is on screen.")
        } catch (e: ApiFailure) { done(null, e); return }
        val adopt = ledger.unfinished().any { it.second.appId == appId && it.second.taskId == taskId }
        val lease = try {
            leases.open(appId, taskId, UUID.randomUUID().toString(), nextNotificationId(),
                AiPresentation(title = AiNotificationCopy.title(title), body = AiNotificationCopy.leaseBody(body),
                    appName = com.wynh.appapp.grants.SubappGrants.displayName(app, appId), open = openIntent), adopt)
        } catch (_: IllegalStateException) {
            done(null, ApiFailure(ApiFailure.Kind.REQUEST_IN_PROGRESS, "Another task of this app already holds a background session.")); return
        }
        ledger.setSession(appId, taskId, lease.id)
        val sessionId = lease.id
        // The handshake can outlast the session: Cancel, revocation, final close or a replacing begin may
        // end it first, so the answer is checked against the table, never assumed.
        withForeground(
            ready = {
                val gone = unavailableSession(appId, taskId, sessionId)
                if (gone == null) lease.confirmed = true
                changed()
                done(if (gone == null) sessionId else null, gone)
            },
            denied = { reason ->
                val gone = unavailableSession(appId, taskId, sessionId)
                if (gone == null) endLease(appId, SessionEnd.DENIED)
                changed()
                done(null, gone ?: ApiFailure(ApiFailure.Kind.BACKGROUND_SERVICE, "Android could not start background work ($reason)."))
            })
        changed()
    }

    /** Why [sessionId] can no longer be used, or null while it is live. */
    private fun unavailableSession(appId: String, taskId: Int, sessionId: String): ApiFailure? = when (val found = leases.lookup(appId, taskId, sessionId)) {
        is LeaseLookup.Live -> null
        is LeaseLookup.Ended -> ApiFailure(found.reason.kind, found.reason.message)
        LeaseLookup.Unknown -> ApiFailure(ApiFailure.Kind.NOT_FOUND, "Session not found.")
    }

    /** The live session id of [appId], for tests that act on it the way the notification does. */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun liveSessionId(appId: String): String? = leases.leaseOf(appId)?.id

    /** Ownership-checked and idempotent: true for an own live or just-ended session, false otherwise. */
    fun endSession(appId: String, taskId: Int, sessionId: String): Boolean = when (val found = leases.lookup(appId, taskId, sessionId)) {
        is LeaseLookup.Live -> { endLease(appId, SessionEnd.RELEASED); changed(); true }
        is LeaseLookup.Ended -> true
        LeaseLookup.Unknown -> false
    }

    /**
     * The owning activity of [taskId] started or stopped. While it is stopped, its sessions have no
     * idle deadline: the page may not run JavaScript then, so a gap is not a sign of abandonment.
     * The session cap, Android's limit, Cancel and task close still apply. Main thread.
     */
    fun setTaskVisible(taskId: Int, visible: Boolean) {
        leases.setVisible(taskId, visible)
        changed()
    }

    /** The page was replaced or reloaded: its sessions are gone, its running requests are not. */
    fun releaseTask(taskId: Int) {
        leases.all().filter { it.taskId == taskId }.forEach { endLease(it.appId, SessionEnd.RELEASED); leases.forget(it.appId) }
        changed()
    }

    private fun endLease(appId: String, reason: SessionEnd) {
        val lease = leases.end(appId, reason) ?: return
        for (id in ledger.unfinishedIn(lease.id)) if (reason.terminalizes) ledger.fail(id, reason.code, reason.message)
        ledger.detachSession(lease.id)
    }

    private val sweep = Runnable { changed() }
    private fun scheduleSweep() {
        main.removeCallbacks(sweep)
        val next = leases.nextDeadline() ?: return
        main.postDelayed(sweep, (next - leases.now()).coerceAtLeast(1))
    }

    /** Recomputes session activity and notifications after any change. Main thread. */
    private fun changed() {
        val busy = ledger.unfinished().map { it.second.appId }.toSet()
        leases.all().forEach { leases.refresh(it, it.appId in busy) }
        leases.due().forEach { (lease, reason) -> endLease(lease.appId, reason) }
        scheduleSweep()
        AiRequestService.reconcile()
    }

    // ---- Foreground handshake -----------------------------------------------------------------

    private class Waiter(val ready: () -> Unit, val denied: (String) -> Unit)
    private val handshake = ForegroundHandshake()
    private val waiters = HashMap<Long, MutableList<Waiter>>()
    private val timeouts = HashMap<Long, Runnable>()

    /** Runs [ready] once the service is confirmed in the foreground, or [denied] with a reason. */
    private fun withForeground(ready: () -> Unit, denied: (String) -> Unit) {
        if (handshake.state == ForegroundHandshake.State.FOREGROUND && !AiRequestService.isRunning()) handshake.reset()
        if (handshake.state == ForegroundHandshake.State.FOREGROUND) { ready(); return }
        val waiter = Waiter(ready, denied)
        if (handshake.state == ForegroundHandshake.State.STARTING) { waiters.getOrPut(handshake.epoch) { mutableListOf() }.add(waiter); return }
        val epoch = handshake.begin()
        waiters.getOrPut(epoch) { mutableListOf() }.add(waiter)
        val timeout = Runnable { timeouts.remove(epoch); onForegroundFailed(epoch, "timed out", stopService = true) }
        timeouts[epoch] = timeout
        main.postDelayed(timeout, timings.handshakeMs)
        try { foregroundStarter.start(epoch) }
        catch (e: Exception) { onForegroundFailed(epoch, e.javaClass.simpleName, stopService = false) }
    }

    /** The service reached startForeground for [epoch]. */
    internal fun onForegroundConfirmed(epoch: Long) {
        if (!handshake.confirm(epoch)) return
        timeouts.remove(epoch)?.let(main::removeCallbacks)
        waiters.remove(epoch)?.forEach { it.ready() }
    }

    /**
     * Starting the foreground state failed or timed out for [epoch], or it was lost later. A pending
     * start denies its waiters; a lost one ends every session and gives running requests a terminal error.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun onForegroundFailed(epoch: Long, reason: String, stopService: Boolean = false) {
        if (handshake.fail(epoch)) {
            timeouts.remove(epoch)?.let(main::removeCallbacks)
            waiters.remove(epoch)?.forEach { it.denied(reason) }
            if (stopService) runCatching { app.stopService(Intent(app, AiRequestService::class.java)) }
        } else if (handshake.lost(epoch)) {
            leases.all().forEach { endLease(it.appId, SessionEnd.DENIED) }
            for ((id, _) in ledger.unfinished()) ledger.fail(id, SessionEnd.DENIED.code, SessionEnd.DENIED.message)
            changed()
        }
    }

    /** The service object for [epoch] was destroyed. */
    internal fun onServiceDestroyed(epoch: Long) {
        val left = handshake.destroyed(epoch) ?: return
        if (left == ForegroundHandshake.State.STARTING) {
            timeouts.remove(epoch)?.let(main::removeCallbacks)
            waiters.remove(epoch)?.forEach { it.denied("service stopped") }
        } else {
            // A confirmed service vanished unexpectedly (a normal idle stop resets the state first, and a stale
            // epoch never reaches here). Nothing keeps the process foreground, so end what depended on it;
            // completed results stay available for saving.
            leases.all().forEach { endLease(it.appId, SessionEnd.DENIED) }
            for ((id, _) in ledger.unfinished()) ledger.fail(id, SessionEnd.DENIED.code, SessionEnd.DENIED.message)
            changed()
        }
    }

    /** The service had nothing to run and is stopping. */
    internal fun onServiceIdle() { handshake.idle() }

    /** Android's foreground-service time limit: sessions end, lease requests get a terminal error, others are cancelled. */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun onServiceTimeout() {
        leases.all().forEach { endLease(it.appId, SessionEnd.TIMEOUT) }
        jobs.filter { requests[it.key]?.done == false }.keys.toList().forEach(::cancel)
        changed()
    }
    fun cancelProvider(providerId: String) {
        ledger.cancelProvider(providerId)
        AiRequestService.reconcile()
    }
    suspend fun signOut(): String {
        cancelProvider("chatgpt")
        inference.clearCatalog()
        return auth.signOut()
    }

    suspend fun exposedModels(providerId: String) = registry.models(providerId)
    suspend fun models() = inference.models()
    suspend fun check(model: String) = checkLock.withLock { inference.check(model) }

    fun close() { scope.cancel() }

    companion object {
        internal const val LEASE_PREFIX = "lease:"
        @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
        const val HANDSHAKE_MS = 5_000L
    }
}
