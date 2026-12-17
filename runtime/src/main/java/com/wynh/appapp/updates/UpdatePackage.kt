package com.wynh.appapp.updates

import com.google.gson.JsonParser
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class GitHubSource(val owner: String, val repository: String, val branch: String) {
    init {
        require(owner.matches(Regex("[A-Za-z0-9_.-]+")) && repository.matches(Regex("[A-Za-z0-9_.-]+"))) { "Invalid GitHub repository" }
        require(branch.isNotBlank() && branch.length <= 200 && !branch.any { it.isISOControl() }) { "Invalid GitHub branch" }
    }
    /** The branch as people read it: a pinned commit shows as its short hash. */
    val ref: String get() = if (branch.matches(Regex("[a-f0-9]{40}"))) "commit ${branch.take(7)}" else branch
    val display: String get() = "$owner/$repository ($ref)"
    /** Stable identity for stored state, independent of how the source is shown. */
    val key: String get() = "$owner/$repository ($branch)"
}

/**
 * Reads a source typed by the user: "owner/repository" (a github.com URL is accepted too) and a branch.
 * Surrounding whitespace, a trailing ".git" and a trailing slash are ignored.
 */
fun parseSource(repository: String, branch: String): GitHubSource {
    val path = repository.trim().removePrefix("https://").removePrefix("http://").removePrefix("github.com/").removeSuffix("/").removeSuffix(".git")
    val parts = path.split('/')
    require(parts.size == 2 && parts.all { it.isNotBlank() }) { "Enter owner/repository" }
    return GitHubSource(parts[0], parts[1], branch.trim())
}

data class UpdatePackage(
    val appId: String, val version: String, val minimumHostVersion: Long,
    val managed: Set<String>, val seeds: Set<String>, val source: GitHubSource,
    // Nullable because update details stored by an older App² are read back by Gson without it.
    private val notes: Map<String, List<String>>? = null,
) {
    /** The publisher's release notes by version (`app2Update.whatsNew`); empty when there are none. See [releaseNotes]. */
    val whatsNew: Map<String, List<String>> get() = notes.orEmpty()


    companion object {
        const val MAX_NOTE_VERSIONS = 1000
        const val MAX_NOTE_LINES = 20
        const val MAX_NOTE_CHARACTERS = 500
        const val MAX_NOTE_VERSION_LENGTH = 100

        /**
         * Reads `app2Update.whatsNew`: version keys mapped to lists of plain-text lines. Release notes
         * are optional, so a malformed field never fails the update: a field that is not an object is
         * ignored, and so is each version whose key or lines break the limits.
         */
        fun releaseNotes(value: com.google.gson.JsonElement?): Map<String, List<String>> {
            if (value == null || !value.isJsonObject) return emptyMap()
            val entries = value.asJsonObject.entrySet()
            if (entries.size > MAX_NOTE_VERSIONS) return emptyMap()
            return entries.mapNotNull { (version, lines) ->
                if (version.isBlank() || version.length > MAX_NOTE_VERSION_LENGTH || version.any(Char::isISOControl)) return@mapNotNull null
                if (!lines.isJsonArray || lines.asJsonArray.size() !in 1..MAX_NOTE_LINES) return@mapNotNull null
                val text = lines.asJsonArray.map { line ->
                    if (!line.isJsonPrimitive || !line.asJsonPrimitive.isString) return@mapNotNull null
                    line.asString.trim().takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return@mapNotNull null
                }
                if (text.sumOf { it.length } > MAX_NOTE_CHARACTERS) null else version.trim() to text
            }.toMap()
        }

        fun parse(text: String): UpdatePackage {
            val root = JsonParser.parseString(text).asJsonObject
            val update = root.getAsJsonObject("app2Update") ?: error("This app has no app2Update metadata")
            fun paths(key: String): Set<String> {
                val items = update.getAsJsonArray(key)?.map { safePath(it.asString) }.orEmpty()
                require(items.size == items.distinct().size) { "Duplicate $key paths" }
                return items.toSet()
            }
            val managed = paths("managedFiles")
            val seeds = paths("seedFiles")
            require(managed.size + seeds.size <= 256 && managed.containsAll(listOf("index.html", "manifest.json"))) { "Package must manage index.html and manifest.json (maximum 256 files)" }
            require(managed.intersect(seeds).isEmpty()) { "Managed and seed files overlap" }
            val all = managed + seeds
            require(all.none { path -> all.any { other -> other.startsWith("$path/") } }) { "File and directory paths overlap" }
            require("app.log" !in all) { "app.log belongs to the user" }
            val id = update.get("appId").asString
            require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{2,127}"))) { "Invalid publisher app ID" }
            val source = update.getAsJsonObject("github")
            val version = root.get("version").asString
            require(version.isNotBlank() && version.length <= 100) { "Invalid version" }
            val minimum = update.get("minimumHostVersionCode").asLong
            require(minimum > 0) { "Invalid minimum host version" }
            return UpdatePackage(id, version, minimum, managed, seeds,
                GitHubSource(source.get("owner").asString, source.get("repository").asString, source.get("branch")?.takeUnless { it.isJsonNull }?.asString ?: "main"),
                releaseNotes(update.get("whatsNew")))
        }
    }
}

/** Thrown when a subapp package requires a higher host compatibility level than this host supports. */
class IncompatibleHostException(val required: Long, val supported: Long) :
    IllegalArgumentException(incompatibleHostMessage(required, supported))

/** Shown when a package needs a newer host compatibility level than this App² supports. */
internal fun incompatibleHostMessage(required: Long, supported: Long) =
    "This update requires runtime compatibility level $required. This app supports level $supported. Update the app first, then try again."

fun safePath(path: String): String {
    require(path.isNotBlank() && path.length <= 240 && !path.contains('\\') && !path.startsWith('/') &&
        path.split('/').all { it.isNotBlank() && it != "." && it != ".." && !it.startsWith('.') && !it.contains(':') && !it.any(Char::isISOControl) }) { "Unsafe package path: $path" }
    return path
}

fun digest(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(32768)
        while (true) { val count = input.read(buffer); if (count < 0) break; md.update(buffer, 0, count) }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** The ID Git gives a file with this content. */
fun gitBlobId(file: File): String {
    val md = MessageDigest.getInstance("SHA-1")
    md.update("blob ${file.length()}\u0000".toByteArray())
    file.inputStream().use { input ->
        val buffer = ByteArray(32768)
        while (true) { val count = input.read(buffer); if (count < 0) break; md.update(buffer, 0, count) }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** File operations and updates share one lock per workspace. */
object WorkspaceLocks {
    private val locks = ConcurrentHashMap<String, Any>()
    fun forWorkspace(directory: File): Any = locks.getOrPut(directory.absolutePath) { Any() }
}
