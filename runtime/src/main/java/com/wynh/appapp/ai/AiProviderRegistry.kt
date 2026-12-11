package com.wynh.appapp.ai

import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.InferenceRepository
import com.wynh.appapp.ai.network.ModelChoice
import java.util.Base64

/** [label] is read on each use, so a renamed service (the custom endpoint's alias) shows its current name. */
class AiProvider(val id: String, private val label: () -> String, val inference: InferenceRepository, val connected: () -> Boolean) {
    constructor(id: String, name: String, inference: InferenceRepository, connected: () -> Boolean) : this(id, { name }, inference, connected)
    val name: String get() = label()
}
data class ExposedProvider(val id: String, val name: String, val connected: Boolean)
data class ModelRoute(val provider: AiProvider, val model: String)

/** Resolves the host's exposed provider(s) without changing underlying connections. */
class AiProviderRegistry(
    private val providerList: () -> List<AiProvider>,
    initialExposure: String = "chatgpt",
    private val allowedModels: (String) -> List<String>? = { null },
    private val providerEnabled: (String) -> Boolean = { true }
) {
    constructor(
        providers: List<AiProvider>,
        initialExposure: String = "chatgpt",
        allowedModels: (String) -> List<String>? = { null },
        providerEnabled: (String) -> Boolean = { true }
    ) : this({ providers }, initialExposure, allowedModels, providerEnabled)

    val providers: List<AiProvider> get() = providerList()

    @Volatile var exposure: String = initialExposure
        private set
    init { require(isValidExposure(initialExposure)) }
    fun setExposure(value: String) { require(isValidExposure(value)); exposure = value }
    fun selectableExposures(): List<ExposedProvider> {
        val ready = providers.filter { it.connected() }.map { ExposedProvider(it.id, it.name, true) }
        return if (ready.size >= 2) ready + ExposedProvider("combined", "Combined", true) else ready
    }
    fun exposed(): ExposedProvider = if (exposure == "combined")
        ExposedProvider("combined", "App² AI", providers.any { it.connected() && providerEnabled(it.id) })
    else providers.firstOrNull { it.id == exposure }?.let { ExposedProvider(it.id, it.name, it.connected()) }
        ?: ExposedProvider(exposure, if (com.wynh.appapp.ai.network.CustomEndpoint.isCustomProviderId(exposure))
            com.wynh.appapp.ai.network.CustomEndpoint.DEFAULT_NAME else exposure, false)

    fun provider(id: String): AiProvider = providers.firstOrNull { it.id == id }
        ?: throw ApiFailure(ApiFailure.Kind.PROVIDER, "Unsupported provider.")
    private fun requireExposed(id: String) {
        if (id != exposure) throw ApiFailure(ApiFailure.Kind.PROVIDER, "This provider is not available to subapps. Review App² Settings → AI.")
    }
    private fun filterModels(p: AiProvider, raw: List<ModelChoice>): List<ModelChoice> {
        val allowed = allowedModels(p.id)?.takeIf { it.isNotEmpty() } ?: return raw
        val bySlug = raw.associateBy { it.slug }
        val filtered = allowed.mapNotNull { bySlug[it] }
        if (filtered.isEmpty() && raw.isNotEmpty()) {
            throw ApiFailure(
                ApiFailure.Kind.INVALID_REQUEST,
                "None of the selected models for ${p.name} are currently available. Review App² Settings → AI."
            )
        }
        return filtered
    }

    suspend fun models(id: String): List<ModelChoice> {
        requireExposed(id)
        if (id != "combined") return provider(id).let { p ->
            requireConnected(p)
            filterModels(p, p.inference.models()).map { model ->
                model.copy(group = p.name, label = model.displayName)
            }.also { _ -> requireExposed(id); requireConnected(p) }
        }
        val connected = providers.filter { it.connected() && providerEnabled(it.id) }
        if (connected.isEmpty()) throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Enable an AI provider in App² Settings → AI.")
        // A provider failure remains visible; never silently hide its catalog.
        val models = connected.flatMap { p -> filterModels(p, p.inference.models()).map { model ->
            model.copy(
                slug = combinedId(p.id, model.slug),
                displayName = "${p.name} · ${model.displayName}",
                group = p.name,
                label = model.displayName
            )
        } }
        requireExposed(id)
        connected.forEach { p ->
            requireConnected(p)
            if (!providerEnabled(p.id)) throw ApiFailure(ApiFailure.Kind.PROVIDER, "This provider is not available to subapps. Review App² Settings → AI.")
        }
        return models
    }
    fun route(id: String, model: String): ModelRoute {
        requireExposed(id)
        val route = if (id == "combined") {
            val parts = model.split(':', limit = 3)
            if (parts.size != 3 || parts[0] != "v1") invalidModel()
            val p = provider(parts[1])
            if (!providerEnabled(p.id)) throw ApiFailure(ApiFailure.Kind.PROVIDER, "This provider is not available to subapps. Review App² Settings → AI.")
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(parts[2]), Charsets.UTF_8) }.getOrElse { invalidModel() }
            if (decoded.isBlank() || combinedId(p.id, decoded) != model) invalidModel()
            ModelRoute(p, decoded)
        } else ModelRoute(provider(id), model)
        requireConnected(route.provider)
        val allowed = allowedModels(route.provider.id)?.takeIf { it.isNotEmpty() }
        if (allowed != null && route.model !in allowed) invalidModel()
        return route
    }
    private fun requireConnected(p: AiProvider) {
        if (!p.connected()) throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Connect ${p.name} in App² Settings → AI.")
    }
    companion object {
        val modes = listOf("chatgpt", "openrouter", "gemini", com.wynh.appapp.ai.network.ClaudeTermuxInferenceRepository.ID, "custom", "combined")
        fun isValidExposure(value: String): Boolean = value in modes || com.wynh.appapp.ai.network.CustomEndpoint.isCustomProviderId(value)
        fun combinedId(provider: String, model: String): String = "v1:$provider:" +
            Base64.getUrlEncoder().withoutPadding().encodeToString(model.toByteArray(Charsets.UTF_8))
        private fun invalidModel(): Nothing = throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Choose a model from the current model list.")
    }
}
