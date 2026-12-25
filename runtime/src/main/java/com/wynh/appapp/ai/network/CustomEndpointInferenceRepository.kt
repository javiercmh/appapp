package com.wynh.appapp.ai.network

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wynh.appapp.ai.AiImage
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * A user-entered OpenAI-compatible service: base URL (the part before `/models`) and API key.
 * HTTPS everywhere; plain HTTP only for servers on a private network (see [requirePrivateIfPlain]).
 */
data class CustomEndpoint(val baseUrl: String, val apiKey: String, val alias: String? = null, val id: String? = null) {
    /** Stable provider ID; legacy single-endpoint saves had no id field and keep [LEGACY_ID]. */
    val providerId: String get() = id?.takeIf(::isCustomProviderId) ?: LEGACY_ID

    /** What the user sees: the optional alias, or the generic name. Gson leaves [alias] null in older saves. */
    val displayName: String get() = alias?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME

    companion object {
        const val DEFAULT_NAME = "Custom endpoint"
        const val NEW_ID = "custom:new"
        const val LEGACY_ID = "custom"
        const val MAX_ALIAS = 40
        const val MAX_ENDPOINTS = 20
        private val CUSTOM_ID = Regex("^custom-[a-f0-9]{8}$")

        fun isCustomProviderId(id: String): Boolean = id == LEGACY_ID || CUSTOM_ID.matches(id)

        fun newId(existingIds: Set<String>): String {
            while (true) {
                val candidate = "custom-${java.util.UUID.randomUUID().toString().replace("-", "").take(8)}"
                if (candidate !in existingIds) return candidate
            }
        }

        fun hostOf(baseUrl: String): String? = baseUrl.toHttpUrlOrNull()?.host?.takeIf { it.isNotBlank() }

        /** Parses both the current JSON array format and legacy single-object saves. */
        fun parseStoredList(raw: String): List<CustomEndpoint> {
            val gson = com.google.gson.Gson()
            val parsed = com.google.gson.JsonParser.parseString(raw)
            val items = when {
                parsed.isJsonArray -> parsed.asJsonArray.mapNotNull { el ->
                    if (!el.isJsonObject) null else gson.fromJson(el, CustomEndpoint::class.java)
                }
                parsed.isJsonObject -> listOf(gson.fromJson(parsed, CustomEndpoint::class.java))
                else -> emptyList()
            }
            val seen = mutableSetOf<String>()
            return items.mapNotNull { ep ->
                val base = normalizeUrl(ep.baseUrl) ?: return@mapNotNull null
                if (!validKey(ep.apiKey)) return@mapNotNull null
                val pid = ep.providerId
                if (!seen.add(pid)) return@mapNotNull null
                CustomEndpoint(base, ep.apiKey, ep.alias?.takeIf { it.isNotBlank() }, pid)
            }
        }

        fun serializeList(endpoints: List<CustomEndpoint>): String =
            com.google.gson.Gson().toJson(endpoints.map { it.copy(id = it.providerId) })

        /** Trimmed alias, null when blank, or throws when it is too long or holds control characters. */
        fun normalizeAlias(raw: String?): String? {
            val alias = raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() } ?: return null
            if (alias.length > MAX_ALIAS || alias.any { it.isISOControl() })
                throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Keep the name to $MAX_ALIAS characters or fewer.")
            return alias
        }

        /** Returns a normalized HTTP(S) base URL, or null when it is not acceptable. */
        fun normalizeUrl(raw: String): String? {
            val url: HttpUrl = raw.trim().toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.query != null || url.fragment != null || url.host.isBlank()) return null
            return url.toString().trimEnd('/')
        }

        /**
         * Plain http:// sends the key unencrypted, so it is allowed only when every address the host
         * resolves to is loopback, link-local or private (RFC 1918, CGNAT/VPN 100.64/10, IPv6 ULA).
         * Blocking DNS: call off the main thread.
         */
        fun requirePrivateIfPlain(baseUrl: String) {
            val url = baseUrl.toHttpUrlOrNull() ?: throw invalidUrl()
            if (url.isHttps) return
            val addresses = try { java.net.InetAddress.getAllByName(url.host).toList() }
            catch (_: java.net.UnknownHostException) { throw ApiFailure(ApiFailure.Kind.NETWORK, "Could not find ${url.host}. Check the URL and that you are on the right network or VPN.") }
            if (addresses.isEmpty() || !addresses.all(::isPrivateAddress)) throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST,
                "Plain http:// is only allowed for servers on a private network. Use https:// for internet services.")
        }

        fun isPrivateAddress(a: java.net.InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
            val b = a.address
            return when (b.size) {
                4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
                16 -> (b[0].toInt() and 0xFE) == 0xFC
                else -> false
            }
        }

        fun invalidUrl() = ApiFailure(ApiFailure.Kind.INVALID_REQUEST,
            "Enter a full URL, such as https://api.example.com/v1, without credentials or a query. Plain http:// works only for servers on a private network.")
        fun validKey(key: String) = key.isNotBlank() && key.length <= 8192 && key.all { it.code in 33..126 }
    }
}

/** Generic OpenAI-compatible Chat Completions adapter. No raw errors or credentials reach subapps. */
class CustomEndpointInferenceRepository(
    private val http: HttpGateway,
    /** Throws when this device may not open a connection to the endpoint. */
    private val requireReachable: suspend (CustomEndpoint) -> Unit = {},
    private val endpoint: () -> CustomEndpoint?
) : InferenceRepository {
    suspend fun verify(candidate: CustomEndpoint): Int {
        requireReachable(candidate)
        return parseModels(http.json(request("models", candidate).build(), maxBytes = 8_388_608, errors = ::errorFor, detail = detail(candidate))).size
    }

    override suspend fun models(): List<ModelChoice> {
        val config = endpoint() ?: throw notConfigured()
        requireReachable(config)
        val models = parseModels(http.json(request("models", config).build(), maxBytes = 8_388_608, errors = ::errorFor, detail = detail(config)))
        if (endpoint() != config) throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "The custom endpoint changed. Load models again.")
        return models
    }
    override suspend fun check(model: String): String = generate(model, "Follow the user's request precisely.", "Say exactly: Hello, AppApp!")
    override suspend fun generate(model: String, instructions: String, input: String, effort: String?, images: List<AiImage>): String {
        if (effort != null) throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Reasoning options are not supported for custom endpoints.")
        val config = endpoint() ?: throw notConfigured()
        if (models().none { it.slug == model }) throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Choose a model from the current custom endpoint model list.")
        val messages = JsonArray().apply {
            if (instructions.isNotBlank()) add(JsonObject().apply { addProperty("role", "system"); addProperty("content", instructions) })
            add(JsonObject().apply { addProperty("role", "user"); add("content", chatUserContent(input, images)) })
        }
        val body = JsonObject().apply { addProperty("model", model); addProperty("stream", false); add("messages", messages) }
        return http.output(parseText(http.completion(request("chat/completions", config)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build(), errors = ::errorFor, detail = detail(config))))
    }
    private fun request(path: String, config: CustomEndpoint): Request.Builder {
        if (!CustomEndpoint.validKey(config.apiKey))
            throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "The custom endpoint key has an invalid format. Replace it in AI services.")
        val base = CustomEndpoint.normalizeUrl(config.baseUrl) ?: throw notConfigured()
        return Request.Builder().url("$base/$path").header("Authorization", "Bearer ${config.apiKey}")
    }
    // The endpoint's own error text (e.g. Ollama's {"error":"…"}) is shown after App²'s message, without the key.
    private fun detail(config: CustomEndpoint) = ProviderDetail("The endpoint", listOf(config.apiKey))
    companion object {
        private fun notConfigured() = ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Add a custom endpoint in AI services.")
        fun parseModels(response: JsonObject): List<ModelChoice> {
            val rows = response.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: throw HttpGateway.malformed()
            val models = rows.mapNotNull { row -> runCatching {
                val id = row.asJsonObject.get("id")?.asString?.takeIf { it.isNotBlank() && it.length <= 512 } ?: return@runCatching null
                ModelChoice(id, id)
            }.getOrNull() }.distinctBy { it.slug }
            if (models.isEmpty()) throw ApiFailure(ApiFailure.Kind.PERMISSION, "The custom endpoint returned no models.")
            return models
        }
        fun parseText(response: JsonObject): String = try { parseCompletedText(response) }
        catch (e: ApiFailure) { throw e }
        catch (_: Exception) { throw HttpGateway.malformed() }

        private fun parseCompletedText(response: JsonObject): String {
            val choices = response.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: throw HttpGateway.malformed()
            if (choices.size() < 1) throw HttpGateway.malformed()
            val choice = choices[0].asJsonObject
            val finish = choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString
            if (finish == "length") throw HttpGateway.incomplete("length")
            if (finish == "content_filter") throw HttpGateway.refused("The custom endpoint")
            if (finish != "stop")
                throw ApiFailure(ApiFailure.Kind.INVALID_RESPONSE, "The custom endpoint did not return a complete response.")
            val message = choice.getAsJsonObject("message") ?: throw HttpGateway.malformed()
            if (message.get("refusal")?.let { !it.isJsonNull && it.asString.isNotBlank() } == true)
                throw HttpGateway.refused("The custom endpoint")
            return message.get("content")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?.takeIf { it.isNotBlank() } ?: throw HttpGateway.malformed()
        }
        fun errorFor(status: Int, @Suppress("UNUSED_PARAMETER") code: String?): ApiFailure = when (status) {
            401 -> ApiFailure(ApiFailure.Kind.AUTHENTICATION, "The custom endpoint rejected the key. Replace it in AI services.")
            402 -> ApiFailure(ApiFailure.Kind.USAGE_LIMIT, "The custom endpoint reports insufficient credit or quota.")
            403 -> ApiFailure(ApiFailure.Kind.PERMISSION, "The custom endpoint does not permit this request.")
            429 -> ApiFailure(ApiFailure.Kind.USAGE_LIMIT, "The custom endpoint's rate limit or quota was reached. Try again later.")
            400, 404, 422 -> ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "The custom endpoint could not accept this model or request. Check the endpoint URL and model.")
            else -> ApiFailure(ApiFailure.Kind.SERVICE, "The custom endpoint could not complete the request. Try again later.")
        }
    }
}
