package com.wynh.appapp.ai.network

import com.google.gson.JsonObject
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiFailure(val kind: Kind, val userMessage: String, val serviceCode: String? = null) : Exception(userMessage) {
    enum class Kind {
        AUTHENTICATION, PERMISSION, USAGE_LIMIT, NETWORK, INVALID_RESPONSE, SERVICE, INVALID_REQUEST, PROVIDER,
        /** The answer is larger than [HttpGateway.maxOutputUnits]; the provider sent nothing wrong. */
        RESPONSE_TOO_LARGE,
        /** The provider ended the answer early, for example at its output-token limit. */
        INCOMPLETE,
        /** The provider refused the request or withheld the answer on policy grounds. */
        REFUSED,
        /** A connection, read or whole-request time limit; never reported as [NETWORK]. */
        TIMEOUT,
        /** Bridge codes are the lower-cased names; these serve operation sessions. */
        BACKGROUND_SERVICE, REQUEST_IN_PROGRESS, NOT_FOUND, SESSION_ENDED, SESSION_CANCELLED, SESSION_IDLE, SESSION_TIMEOUT
    }
}

/**
 * [maxOutputUnits] bounds the text of one answer (UTF-16 units), not the bytes on the wire: the host
 * holds the whole answer in memory until it is acknowledged, so the bound protects the process, and
 * with it every other app's running request, from running out of memory.
 */
class HttpGateway(
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build(),
    val maxOutputUnits: Int = deviceOutputUnits()
) {
    /**
     * Generation has no whole-call deadline: a long answer that keeps arriving is not an error. The
     * connect and read timeouts catch a dead connection; the request ceiling, the session cap and
     * Cancel bound the rest.
     */
    private val streamClient = client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).build()
    /** A non-streamed answer arrives in one piece at the end, so the wait for its first byte is the whole generation. */
    private val completionClient = streamClient.newBuilder().readTimeout(COMPLETION_READ_MS, TimeUnit.MILLISECONDS).build()

    suspend fun json(request: Request, maxBytes: Long = 1_048_576, errors: (Int, String?) -> ApiFailure = ::errorFor, detail: ProviderDetail? = null): JsonObject =
        request(client, request, errors, detail) { response -> parseJson(boundedBody(response, maxBytes)) }

    /** A non-streamed generation: no whole-call deadline, a body large enough for [maxOutputUnits] of text. */
    suspend fun completion(request: Request, errors: (Int, String?) -> ApiFailure = ::errorFor, detail: ProviderDetail? = null): JsonObject =
        request(completionClient, request, errors, detail) { response -> parseJson(boundedBody(response, maxOutputUnits * 4L)) }

    /** The text of a completed non-streamed answer, rejected when it is above [maxOutputUnits]. */
    fun output(text: String): String = if (text.length > maxOutputUnits) throw tooLarge(maxOutputUnits) else text

    private fun parseJson(text: String): JsonObject = try { JsonParser.parseString(text).asJsonObject } catch (_: Exception) { throw malformed() }

    suspend fun textStream(request: Request): String = request(streamClient, request) { response ->
        val mediaType = response.body?.contentType()
        // Some successful responses omit Content-Type. Recognize actual SSE framing
        // without accepting arbitrary JSON/HTML or weakening terminal-event validation.
        val untypedEventStream = response.header("Content-Type") == null &&
            response.peekBody(1_024).string().trimStart().let {
                it.startsWith("data:") || it.startsWith("event:") || it.startsWith(":")
            }
        if ((mediaType?.type != "text" || mediaType.subtype != "event-stream") && !untypedEventStream) {
            val format = when {
                mediaType == null -> "missing content type"
                mediaType.type == "application" && mediaType.subtype == "json" -> "application/json"
                mediaType.type == "text" && mediaType.subtype == "html" -> "text/html"
                mediaType.type == "text" && mediaType.subtype == "plain" -> "text/plain"
                else -> "other content type"
            }
            throw ApiFailure(ApiFailure.Kind.INVALID_RESPONSE,
                "OpenAI did not return the requested event stream (HTTP ${response.code}; $format). Please try again.")
        }
        response.body?.byteStream()?.bufferedReader(Charsets.UTF_8)?.let { SseTextParser.read(it, maxOutputUnits) } ?: throw malformed()
    }

    suspend fun empty(request: Request) { request(client, request) { Unit } }

    private suspend fun <T> request(client: OkHttpClient, request: Request, errors: (Int, String?) -> ApiFailure = ::errorFor, detail: ProviderDetail? = null, consume: (Response) -> T): T {
        coroutineContext.ensureActive()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(connectionFailure(e, request.url.host))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        try {
                            if (!it.isSuccessful) {
                                val parsed = runCatching { JsonParser.parseString(boundedBody(it)) }.getOrNull()
                                val errorRoot = when {
                                    parsed?.isJsonObject == true -> parsed.asJsonObject
                                    parsed?.isJsonArray == true && parsed.asJsonArray.size() > 0 && parsed.asJsonArray[0].isJsonObject ->
                                        parsed.asJsonArray[0].asJsonObject
                                    else -> null
                                }
                                val error = errorRoot?.get("error")
                                val code = runCatching {
                                    if (error?.isJsonPrimitive == true) error.asString else error?.asJsonObject?.get("code")?.asString
                                }.getOrNull()
                                val failure = if (isRefusal(code, error)) refused(detail?.source ?: "ChatGPT") else errors(it.code, code)
                                throw detail?.appendTo(failure, providerMessage(error)) ?: failure
                            }
                            val result = consume(it)
                            if (continuation.isActive) continuation.resume(result)
                        } catch (e: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(
                                if (e is ApiFailure || e is com.wynh.appapp.ai.auth.AuthFailure) e
                                else if (e is java.net.SocketTimeoutException) ApiFailure(ApiFailure.Kind.TIMEOUT,
                                    "The AI service stopped sending data for ${client.readTimeoutMillis / 1000} seconds. Please try again.")
                                else if (isTimeout(e)) ApiFailure(ApiFailure.Kind.TIMEOUT,
                                    "The AI service did not finish within ${client.callTimeoutMillis / 1000} seconds. Please try again.")
                                else if (e is IOException) ApiFailure(ApiFailure.Kind.NETWORK, "The response was interrupted. Please try again.")
                                else malformed())
                        }
                    }
                }
            })
        }
    }

    private fun boundedBody(response: Response, maxBytes: Long = 1_048_576): String {
        val source = response.body?.source() ?: throw malformed()
        if (source.request(maxBytes + 1)) throw ApiFailure(ApiFailure.Kind.RESPONSE_TOO_LARGE,
            "The response was larger than this app accepts for this request. Ask for a shorter result.")
        return source.readUtf8()
    }

    companion object {
        /** The smallest answer bound on any device: four times the largest answer a current subapp asks for. */
        const val MIN_OUTPUT_UNITS = 4_194_304
        const val MAX_OUTPUT_UNITS = 33_554_432
        internal const val COMPLETION_READ_MS = 10 * 60_000L

        /**
         * One thirty-second of the heap, within [MIN_OUTPUT_UNITS]..[MAX_OUTPUT_UNITS]: an answer of that size
         * costs two bytes per unit, more while it grows, plus copies for the ledger and the page.
         */
        fun deviceOutputUnits(heapBytes: Long = Runtime.getRuntime().maxMemory()): Int =
            (heapBytes / 32).coerceIn(MIN_OUTPUT_UNITS.toLong(), MAX_OUTPUT_UNITS.toLong()).toInt()

        /** OkHttp reports a socket timeout as [java.net.SocketTimeoutException] and a whole-call timeout as "timeout". */
        fun isTimeout(error: Throwable): Boolean =
            error is java.net.SocketTimeoutException || (error is InterruptedIOException && error.message == "timeout")

        fun tooLarge(maxOutputUnits: Int) = ApiFailure(ApiFailure.Kind.RESPONSE_TOO_LARGE,
            "The response was larger than this app can hold on this device (${"%,d".format(java.util.Locale.ROOT, maxOutputUnits)} characters). Ask for a shorter result.")

        fun refused(source: String) = ApiFailure(ApiFailure.Kind.REFUSED, "$source declined this request.")

        /** Policy refusals: codes such as bio_policy, or OpenRouter's moderation error naming the flagged input. */
        fun isRefusal(code: String?, error: JsonElement? = null): Boolean =
            code != null && (code.endsWith("_policy") || code.endsWith("policy_violation")) ||
                runCatching { error?.asJsonObject?.getAsJsonObject("metadata")?.has("flagged_input") == true }.getOrDefault(false)

        fun incomplete(reason: String?) = ApiFailure(ApiFailure.Kind.INCOMPLETE,
            "The model stopped before finishing the response" + (reason?.takeIf { it.matches(Regex("[a-z_]{1,40}")) }?.let { " ($it)" } ?: "") + ".")

        fun connectionFailure(error: IOException, host: String? = null): ApiFailure {
            val detail = when (error) {
                is java.net.UnknownHostException -> "The service hostname could not be resolved. Check your network or private DNS settings."
                is javax.net.ssl.SSLException -> "A secure connection to the AI service could not be established. Check the device date and network configuration."
                is InterruptedIOException -> if (isTimeout(error)) "The AI service did not respond in time. Please try again."
                    else "The connection failed. Check your internet connection and try again."
                else -> "The connection failed. Check your internet connection and try again."
            }
            // Class names are safe diagnostics; exception messages can contain request details.
            val endpoint = host?.takeIf { it in setOf("auth.openai.com", "api.openai.com") }?.let { " · $it" } ?: ""
            val kind = if (isTimeout(error)) ApiFailure.Kind.TIMEOUT else ApiFailure.Kind.NETWORK
            return ApiFailure(kind, "$detail (${error.javaClass.simpleName}$endpoint)")
        }
        /** The provider's own explanation in an error body: `{"error":"…"}` (Ollama) or `{"error":{"message":"…"}}`. */
        fun providerMessage(error: JsonElement?): String? = runCatching {
            when {
                error == null || error.isJsonNull -> null
                error.isJsonPrimitive -> error.asString
                error.isJsonObject -> error.asJsonObject.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                else -> null
            }
        }.getOrNull()
        fun malformed() = ApiFailure(ApiFailure.Kind.INVALID_RESPONSE, "The service returned an unexpected response. Please try again.")
        fun errorFor(status: Int, code: String?): ApiFailure = when {
            code == "subscription_sharing_usage_limit_exceeded" || code == "subscription_sharing_usage_unavailable" || status == 429 ->
                ApiFailure(ApiFailure.Kind.USAGE_LIMIT, "ChatGPT plan usage is unavailable or has reached a limit. Review app access and usage in ChatGPT settings, then try again later.")
            status == 401 || code == "invalid_grant" || code == "invalid_token" -> ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Your ChatGPT session needs attention. Sign in again.", code)
            status == 403 -> ApiFailure(ApiFailure.Kind.PERMISSION, "This account does not permit this request. Review ChatGPT plan access in ChatGPT settings.")
            else -> ApiFailure(ApiFailure.Kind.SERVICE, "The service could not complete the request. Please try again.")
        }
    }
}

/**
 * Opt-in for providers whose error text helps the user (custom endpoints such as Ollama, OpenRouter): the
 * provider's explanation is appended to App²'s message as `<source> said: “…”`. The text comes from outside,
 * so it is bounded, control characters, URLs, bearer tokens and long key-like runs are removed, and so is every
 * literal occurrence of [secrets] (the configured key). Blank or fully removed text leaves the failure unchanged.
 */
class ProviderDetail(val source: String, secrets: List<String> = emptyList()) {
    private val secrets = secrets.filter { it.length >= 8 }

    fun appendTo(failure: ApiFailure, raw: String?): ApiFailure {
        val text = clean(raw) ?: return failure
        return ApiFailure(failure.kind, "${failure.userMessage} $source said: “$text”", failure.serviceCode)
    }

    fun clean(raw: String?): String? {
        var text = raw ?: return null
        for (secret in secrets) text = text.replace(secret, "")
        text = text.replace(CONTROL, " ").replace(URL, "").replace(BEARER, "").replace(KEY_PREFIX, "").replace(LONG_RUN, "")
            .replace(SPACES, " ").trim().trim('“', '”', '"')
        if (text.none { it.isLetterOrDigit() }) return null
        return if (text.length > MAX_UNITS) text.take(MAX_UNITS).trimEnd() + "…" else text
    }

    companion object {
        const val MAX_UNITS = 300
        private val CONTROL = Regex("[\\p{Cc}\\p{Cf}]")
        private val URL = Regex("(?i)\\b(?:https?|wss?)://\\S+")
        private val BEARER = Regex("(?i)\\bbearer\\s+\\S+")
        private val KEY_PREFIX = Regex("\\b(?:(?:sk|pk|rk|or|key)-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{16,})")
        private val LONG_RUN = Regex("[A-Za-z0-9_+/=-]{32,}")
        private val SPACES = Regex("\\s+")
    }
}
