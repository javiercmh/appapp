package com.wynh.appapp.ai.network

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wynh.appapp.ai.AiImage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Google Gemini API adapter using the official OpenAI-compatible endpoints
 * (`https://generativelanguage.googleapis.com/v1beta/openai`).
 * No raw errors, credentials or reasoning text reach subapps.
 */
class GeminiInferenceRepository(
    private val http: HttpGateway,
    private val key: () -> String?
) : InferenceRepository {
    suspend fun verifyKey(candidate: String): Int {
        val response = http.json(
            request("models", candidate).build(),
            maxBytes = 8_388_608,
            errors = ::verifyErrorFor,
            detail = detail(candidate)
        )
        return parseModels(response).size
    }

    override suspend fun models(): List<ModelChoice> {
        val token = key() ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Gemini API key in AI services.")
        val response = http.json(
            request("models", token).build(),
            maxBytes = 8_388_608,
            errors = ::verifyErrorFor,
            detail = detail(token)
        )
        val models = parseModels(response)
        // Do not publish a catalog fetched for credentials that changed in flight.
        if (key() != token) throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Gemini connection changed. Load models again.")
        return models
    }

    override suspend fun check(model: String): String =
        generate(model, "Follow the user's request precisely.", "Say exactly: Hello, AppApp!")

    override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<AiImage>): String {
        val selected = models().firstOrNull { it.slug == model }
            ?: throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Choose a model from the current Gemini model list.")
        if (effort != null && effort !in selected.reasoningLevels) {
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "This reasoning option is not supported for $model.")
        }
        val token = key() ?: throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a Gemini API key in AI services.")
        val messages = JsonArray().apply {
            if (instructions.isNotBlank()) add(JsonObject().apply { addProperty("role", "system"); addProperty("content", instructions) })
            add(JsonObject().apply { addProperty("role", "user"); add("content", chatUserContent(input, images)) })
        }
        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("stream", false)
            add("messages", messages)
            if (effort != null) addProperty("reasoning_effort", effort)
        }
        return http.output(parseText(http.completion(
            request("chat/completions", token)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build(),
            errors = ::errorFor,
            detail = detail(token)
        )))
    }

    private fun detail(token: String) = ProviderDetail(SOURCE, listOf(token))

    private fun request(path: String, token: String): Request.Builder {
        if (!validKey(token))
            throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Gemini API key has an invalid format. Replace it in AI services.")
        return Request.Builder().url("$BASE/$path").header("Authorization", "Bearer $token")
    }

    companion object {
        const val BASE = "https://generativelanguage.googleapis.com/v1beta/openai"
        private const val SOURCE = "Gemini"
        private val NON_CHAT_TOKENS = listOf(
            "embedding", "imagen", "veo", "lyria", "aqa", "-tts", "native-audio", "robotics", "computer-use"
        )
        private val THINKING_PREFIXES = listOf("gemini-2.5-", "gemini-3", "gemini-4")

        fun validKey(key: String): Boolean = key.isNotBlank() && key.length <= 8192 && key.all { it.code in 33..126 }

        fun reasoningLevels(slug: String): List<String> {
            val lower = slug.lowercase()
            if (lower.contains("-image")) return emptyList()
            return if (THINKING_PREFIXES.any(lower::startsWith)) listOf("low", "medium", "high") else emptyList()
        }

        fun parseModels(response: JsonObject): List<ModelChoice> {
            val rows = response.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: throw HttpGateway.malformed()
            val all = rows.mapNotNull { row ->
                runCatching {
                    val raw = row.asJsonObject.get("id")?.asString?.trim() ?: return@runCatching null
                    val slug = raw.removePrefix("models/").takeIf { it.isNotBlank() && it.length <= 512 } ?: return@runCatching null
                    ModelChoice(slug, slug, reasoningLevels(slug), images = if (slug.lowercase().startsWith("gemini-")) true else null)
                }.getOrNull()
            }.distinctBy { it.slug }
            val filtered = all.filterNot { m ->
                val lower = m.slug.lowercase()
                NON_CHAT_TOKENS.any(lower::contains)
            }
            val result = filtered.ifEmpty { all }
            if (result.isEmpty()) throw ApiFailure(ApiFailure.Kind.PERMISSION, "Gemini returned no available models for this API key.")
            return result
        }

        fun parseText(response: JsonObject): String = try {
            parseCompletedText(response)
        } catch (e: ApiFailure) {
            throw e
        } catch (_: Exception) {
            throw HttpGateway.malformed()
        }

        private fun parseCompletedText(response: JsonObject): String {
            if (response.has("error")) {
                val status = runCatching { response.getAsJsonObject("error").get("code").asInt }.getOrDefault(500)
                throw ProviderDetail(SOURCE).appendTo(errorFor(status, null), HttpGateway.providerMessage(response.get("error")))
            }
            val choices = response.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: throw HttpGateway.malformed()
            if (choices.size() < 1) throw HttpGateway.malformed()
            val choice = choices[0].asJsonObject
            val finish = choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString
            if (finish == "length") throw HttpGateway.incomplete("length")
            if (finish == "content_filter") throw HttpGateway.refused("Gemini")
            if (finish != "stop") throw ApiFailure(ApiFailure.Kind.INVALID_RESPONSE, "Gemini did not return a complete, unblocked response.")
            val message = choice.getAsJsonObject("message") ?: throw HttpGateway.malformed()
            if (message.get("refusal")?.let { !it.isJsonNull && it.asString.isNotBlank() } == true)
                throw HttpGateway.refused("Gemini")
            return message.get("content")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?.takeIf { it.isNotBlank() } ?: throw HttpGateway.malformed()
        }

        /** On GET /models there are no user parameters, so HTTP 400 (Google's INVALID_ARGUMENT for bad keys) is an auth failure. */
        fun verifyErrorFor(status: Int, code: String?): ApiFailure =
            if (status == 400) ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Gemini API key is invalid or expired. Replace it in AI services.")
            else errorFor(status, code)

        fun errorFor(status: Int, @Suppress("UNUSED_PARAMETER") code: String?): ApiFailure = when (status) {
            401 -> ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Gemini API key is invalid or expired. Replace it in AI services.")
            403 -> ApiFailure(ApiFailure.Kind.PERMISSION, "Gemini does not permit this request. Review your Google AI Studio API key and project access.")
            429 -> ApiFailure(ApiFailure.Kind.USAGE_LIMIT, "Gemini quota or rate limit reached. Try again later or review your Google AI Studio quota.")
            400, 404, 422 -> ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Gemini could not accept this model or request. Refresh models and check your selection.")
            else -> ApiFailure(ApiFailure.Kind.SERVICE, "Gemini could not complete the request. Try again later.")
        }
    }
}
