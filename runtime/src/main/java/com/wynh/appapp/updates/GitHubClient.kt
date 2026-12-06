package com.wynh.appapp.updates

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * A non-success HTTP status from GitHub. It stays an [IllegalArgumentException] so existing callers
 * keep treating it as a failed request; callers that must tell a missing file apart check [status].
 */
class GitHubHttpException(val status: Int, message: String) : IllegalArgumentException(message)

/**
 * Bounded HTTPS client shared by the GitHub importer and updater. Every response is streamed under a
 * per-response cap and a cumulative cap, the whole session has a deadline, and redirects are never
 * followed automatically: up to [maxRedirects] hops are followed only when they stay on https and
 * an allowed GitHub host.
 */
class GitHubClient(
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val userAgent: String,
    private val totalLimit: Long,
    private val maxRedirects: Int = 0,
    timeoutMillis: Long? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val hosts: Set<String> = HOSTS,
) {
    private val deadline = timeoutMillis?.let { clock() + it }
    private val received = java.util.concurrent.atomic.AtomicLong()
    /** Bytes received so far across every response; safe to share between download threads. */
    val bytes: Long get() = received.get()

    fun get(address: String, limit: Long, accept: String? = null): ByteArray = ByteArrayOutputStream().also { output ->
        request(address, accept) { copy(it, output, limit) }
    }.toByteArray()

    /** Streams one response to [output]. [progress] receives the bytes written so far and may throw to stop. */
    fun download(address: String, limit: Long, output: java.io.OutputStream, progress: (Long) -> Unit) =
        request(address, null) { copy(it, output, limit, progress = progress) }

    private fun <T> request(address: String, accept: String?, consume: (java.io.InputStream) -> T): T {
        var url = checked(URL(address))
        for (hop in 0..maxRedirects) {
            checkDeadline()
            val connection = connect(url)
            connection.connectTimeout = 15_000; connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", userAgent)
            accept?.let { connection.setRequestProperty("Accept", it) }
            try {
                val status = connection.responseCode
                if (status in REDIRECTS && hop < maxRedirects) {
                    val location = requireNotNull(connection.getHeaderField("Location")) { "GitHub redirect has no destination" }
                    url = checked(URL(url, location))
                    continue
                }
                if (status !in 200..299) {
                    val detail = runCatching {
                        val body = ByteArrayOutputStream().also { out -> connection.errorStream?.use { copy(it, out, 64 * 1024, counted = false) } }.toByteArray()
                        JsonParser.parseString(body.toString(Charsets.UTF_8)).asJsonObject.get("message").asString
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                    throw GitHubHttpException(status, "GitHub request failed ($status)" + (detail?.let { ": $it" } ?: "; check connectivity and repository access"))
                }
                return connection.inputStream.use(consume)
            } finally { connection.disconnect() }
        }
        throw IllegalArgumentException("GitHub redirected too many times")
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream, limit: Long, counted: Boolean = true, progress: (Long) -> Unit = {}) {
        var written = 0L
        val buffer = ByteArray(8192)
        while (true) {
            checkDeadline()
            val count = input.read(buffer); if (count < 0) break
            val total = if (counted) received.addAndGet(count.toLong()) else bytes
            require(written + count <= limit && total <= totalLimit) { "GitHub download exceeds size limit" }
            output.write(buffer, 0, count)
            written += count
            progress(written)
        }
    }

    private fun checkDeadline() = require(deadline == null || clock() <= deadline) { "GitHub download timed out" }

    private fun checked(url: URL): URL {
        require(url.protocol == "https" && url.host.lowercase() in hosts && (url.port == -1 || url.port == 443) && url.userInfo == null) {
            "GitHub redirected to an unsupported location"
        }
        return url
    }

    companion object {
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val HOSTS = setOf("api.github.com", "raw.githubusercontent.com", "codeload.github.com", "objects.githubusercontent.com")
    }
}
