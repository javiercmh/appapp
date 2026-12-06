package com.wynh.appapp.updates

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Downloads the APK of an App² release and keeps it only when its size and SHA-256 match GitHub's record. */
class HostUpdateDownloader(
    private val directory: File,
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private fun target(release: VersionUpdateChecker.Release) = File(directory, "${release.tag}.apk")

    /** The verified file of an earlier download, if it is still there. */
    fun existing(release: VersionUpdateChecker.Release): File? {
        val apk = release.apk ?: return null
        return target(release).takeIf { it.isFile && it.length() == apk.size && digest(it) == apk.sha256 }
    }

    /** [progress] receives the bytes so far; whatever it throws stops the download and leaves no file. */
    fun download(release: VersionUpdateChecker.Release, progress: (Long) -> Unit): File {
        val apk = requireNotNull(release.apk) { "This release has no APK" }
        check(directory.isDirectory || directory.mkdirs()) { "Could not prepare the download" }
        val partial = File.createTempFile("download-", ".part", directory)
        try {
            val sha256 = MessageDigest.getInstance("SHA-256")
            val client = GitHubClient(connect, "AppApp-Updater", apk.size, maxRedirects = 3, timeoutMillis = 15 * 60_000, hosts = HOSTS)
            DigestOutputStream(partial.outputStream().buffered(), sha256).use { client.download(apk.url, apk.size, it, progress) }
            require(partial.length() == apk.size && sha256.digest().joinToString("") { "%02x".format(it) } == apk.sha256) { "The download did not match the published file" }
            val target = target(release)
            check(partial.renameTo(target)) { "Could not save the download" }
            directory.listFiles()?.forEach { if (it != target && it.name.endsWith(".apk")) it.delete() }
            return target
        } finally { partial.delete() }
    }

    companion object {
        const val MAX_BYTES = 200L * 1024 * 1024
        /** GitHub serves release files through a redirect to one of its asset hosts. */
        private val HOSTS = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}
