package com.wynh.appapp.ai.network

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wynh.appapp.ai.AiImage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Claude API adapter (`https://api.anthropic.com/v1`): the Models API for the catalog and the Messages
 * API for text. Billing goes to the key's Claude Console organization. No raw errors, credentials or
 * thinking text reach subapps.
 */
class ClaudeInferenceRepository(
    private val http: HttpGateway,
    private val key: () -> String?
) : InferenceRepository {
    /** Verifies a key by listing models; nothing is generated or billed. */
    suspend fun verifyKey(candidate: String): Int = fetchModels(candidate).size

    override suspend fun models(): List<ModelChoice> {
        val token = key() ?: throw notConnected()
        val models = fetchModels(token)
        // Do not publish a catalog fetched for credentials that changed in flight.
        if (key() != token) throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Claude connection changed. Load models again.")
        return models
    }

    override suspend fun check(model: String): String =
        generate(model, "Follow the user's request precisely.", "Say exactly: Hello, AppApp!")

    override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<AiImage>): String {
        val selected = models().firstOrNull { it.slug == model }
            ?: throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Choose a model from the current Claude model list.")
        if (effort != null && effort !in selected.reasoningLevels)
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "This reasoning option is not supported for ${selected.displayName}.")
        val token = key() ?: throw notConnected()
        val fallback = model in SERVER_FALLBACK_MODELS
        val request = request("messages", token)
            .post(body(model, instructions, input, effort, fallback, images).toString().toRequestBody("application/json".toMediaType()))
        if (fallback) request.header("anthropic-beta", FALLBACK_BETA)
        return http.output(parseText(http.completion(request.build(), errors = ::errorFor, detail = detail(token))))
    }

    private suspend fun fetchModels(token: String): List<ModelChoice> {
        val rows = mutableListOf<JsonObject>()
        var after: String? = null
        repeat(MAX_MODEL_PAGES) {
            val url = "models?limit=$MODEL_PAGE_SIZE" + (after?.let { "&after_id=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
            val page = http.json(request(url, token).build(), maxBytes = 8_388_608, errors = ::errorFor, detail = detail(token))
            val data = page.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: throw HttpGateway.malformed()
            data.forEach { if (it.isJsonObject) rows += it.asJsonObject }
            val more = page.get("has_more")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
            after = page.get("last_id")?.takeIf { it.isJsonPrimitive }?.asString
            if (!more || after.isNullOrBlank()) return parseModels(rows)
        }
        return parseModels(rows)
    }

    private fun detail(token: String) = ProviderDetail(SOURCE, listOf(token))

    private fun request(path: String, token: String): Request.Builder {
        if (!validKey(token))
            throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Claude API key has an invalid format. Replace it in AI services.")
        return Request.Builder().url("$BASE/$path")
            .header("x-api-key", token)
            .header("anthropic-version", API_VERSION)
    }

    companion object {
        const val ID = "claude"
        const val NAME = "Claude"
        const val BASE = "https://api.anthropic.com/v1"
        const val API_VERSION = "2026-10-21"
        /** The non-streamed reply must finish within the gateway's read timeout, so the output cap stays moderate. */
        const val MAX_TOKENS = 16_000
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
        /** Models that accept `fallbacks: "default"`: a safety decline is re-run on a suitable model in the same call. */
        val SERVER_FALLBACK_MODELS = setOf("claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5")
        private const val SOURCE = "Claude"
        private const val MODEL_PAGE_SIZE = 1000
        private const val MAX_MODEL_PAGES = 5
        private val EFFORTS = listOf("low", "medium", "high", "xhigh", "max")

        fun validKey(key: String): Boolean = key.isNotBlank() && key.length <= 8192 && key.all { it.code in 33..126 }

        private fun notConnected() = ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Claude API key in AI services.")

        fun body(model: String, instructions: String, input: String, effort: String?, fallback: Boolean, images: List<AiImage> = emptyList()) = JsonObject().apply {
            addProperty("model", model)
            addProperty("max_tokens", MAX_TOKENS)
            if (instructions.isNotBlank()) addProperty("system", instructions)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    if (images.isEmpty()) addProperty("content", input) else add("content", JsonArray().apply {
                        images.forEach { image ->
                            add(JsonObject().apply {
                                addProperty("type", "image")
                                add("source", JsonObject().apply {
                                    addProperty("type", "base64"); addProperty("media_type", image.mimeType); addProperty("data", image.base64)
                                })
                            })
                        }
                        if (input.isNotBlank()) add(JsonObject().apply { addProperty("type", "text"); addProperty("text", input) })
                    })
                })
            })
            if (effort != null) add("output_config", JsonObject().apply { addProperty("effort", effort) })
            if (fallback) addProperty("fallbacks", "default")
        }

        /** Effort levels the Models API reports as supported; none for models without the effort parameter. */
        fun effortLevels(model: JsonObject): List<String> = runCatching {
            val effort = model.getAsJsonObject("capabilities")?.getAsJsonObject("effort") ?: return@runCatching emptyList()
            if (effort.get("supported")?.asBoolean != true) return@runCatching emptyList()
            EFFORTS.filter { level -> effort.getAsJsonObject(level)?.get("supported")?.asBoolean == true }
        }.getOrDefault(emptyList())

        fun parseModels(rows: List<JsonObject>): List<ModelChoice> {
            val models = rows.mapNotNull { row ->
                runCatching {
                    val id = row.get("id")?.asString?.trim()?.takeIf { it.isNotBlank() && it.length <= 512 } ?: return@runCatching null
                    val name = row.get("display_name")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() } ?: id
                    ModelChoice(id, name, effortLevels(row), images = true)
                }.getOrNull()
            }.distinctBy { it.slug }
            if (models.isEmpty()) throw ApiFailure(ApiFailure.Kind.PERMISSION, "Claude returned no available models for this API key.")
            return models
        }

        fun parseText(response: JsonObject): String = try {
            parseCompletedText(response)
        } catch (e: ApiFailure) {
            throw e
        } catch (_: Exception) {
            throw HttpGateway.malformed()
        }

        private fun parseCompletedText(response: JsonObject): String {
            when (val stop = response.get("stop_reason")?.takeIf { !it.isJsonNull }?.asString) {
                "end_turn", "stop_sequence" -> Unit
                "max_tokens", "model_context_window_exceeded" -> throw HttpGateway.incomplete(stop)
                "refusal" -> throw ApiFailure(ApiFailure.Kind.INVALID_RESPONSE, "Claude declined this request.")
                else -> throw ApiFailure(ApiFailure.Kind.INVALID_RESPONSE, "Claude did not return a complete response.")
            }
            val content = response.get("content")?.takeIf { it.isJsonArray }?.asJsonArray ?: throw HttpGateway.malformed()
            // Only text blocks are the answer; thinking and fallback blocks are skipped.
            return content.filter { it.isJsonObject && it.asJsonObject.get("type")?.asString == "text" }
                .joinToString("") { it.asJsonObject.get("text").asString }
                .takeIf { it.isNotBlank() } ?: throw HttpGateway.malformed()
        }

        fun errorFor(status: Int, @Suppress("UNUSED_PARAMETER") code: String?): ApiFailure = when (status) {
            401 -> ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Claude API key is invalid or was revoked. Replace it in AI services.")
            402 -> ApiFailure(ApiFailure.Kind.USAGE_LIMIT, "Your Claude Console organization has no credits left. Add credits in the Claude Console.")
            403 -> ApiFailure(ApiFailure.Kind.PERMISSION, "Claude does not permit this request for this API key.")
            429 -> ApiFailure(ApiFailure.Kind.USAGE_LIMIT, "Claude rate or spend limit reached. Try again later or review your limits in the Claude Console.")
            400, 404, 413, 422 -> ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Claude could not accept this model or request. Refresh models and check your selection.")
            529 -> ApiFailure(ApiFailure.Kind.SERVICE, "Claude is temporarily overloaded. Try again shortly.")
            else -> ApiFailure(ApiFailure.Kind.SERVICE, "Claude could not complete the request. Try again later.")
        }
    }
}
