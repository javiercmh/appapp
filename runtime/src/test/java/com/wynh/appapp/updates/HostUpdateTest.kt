package com.wynh.appapp.updates

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class HostUpdateTest {
    private val directory: File = Files.createTempDirectory("host-update").toFile()
    @After fun clean() { directory.deleteRecursively() }

    private val body = ByteArray(200_000) { (it % 251).toByte() }
    private val sha = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    private class Response(url: URL, private val body: ByteArray, private val location: String? = null) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = if (location != null) 302 else 200
        override fun getHeaderField(name: String?) = location.takeIf { name == "Location" }
        override fun getInputStream() = body.inputStream()
    }
    private fun json(tag: String, pre: Boolean, asset: String, digest: String? = "sha256:$sha", size: Int = body.size) =
        """{"tag_name":"$tag","prerelease":$pre,"draft":false,"body":null,"assets":[
            {"name":"$asset.sha256","size":80,"digest":"sha256:${"0".repeat(64)}"},
            {"name":"$asset","size":$size,"digest":${digest?.let { "\"$it\"" }},"browser_download_url":"https://untrusted.invalid/x.apk"}]}"""
    private fun release(digest: String = sha, size: Long = body.size.toLong()) = VersionUpdateChecker.Release("2.0", "page", tag = "v2.0",
        apk = VersionUpdateChecker.Apk("https://github.com/javiercmh/appapp/releases/download/v2.0/AppApp-2.0.apk", size, digest))

    @Test fun theApkAddressComesFromTheTagAndExpectedName() {
        val stable = VersionUpdateChecker.parseRelease(json("v2.0", false, "AppApp-2.0.apk"), false)!!
        assertEquals(VersionUpdateChecker.Apk("https://github.com/javiercmh/appapp/releases/download/v2.0/AppApp-2.0.apk", body.size.toLong(), sha), stable.apk)
        val dev = VersionUpdateChecker.parseRelease(json("dev-7", true, "app2-dev.apk"), true)!!
        assertEquals("https://github.com/javiercmh/appapp/releases/download/dev-7/app2-dev.apk", dev.apk!!.url)
    }

    @Test fun aReleaseWithoutAVerifiableApkStillCounts() {
        for (text in listOf(json("v2.0", false, "Other.apk"), json("v2.0", false, "AppApp-2.0.apk", digest = null),
            json("v2.0", false, "AppApp-2.0.apk", digest = "md5:1"), json("v2.0", false, "AppApp-2.0.apk", size = 0))) {
            val parsed = VersionUpdateChecker.parseRelease(text, false)!!
            assertEquals("2.0", parsed.version)
            assertNull(parsed.apk)
        }
    }

    @Test fun downloadFollowsGitHubsRedirectAndIsFoundAgain() {
        val downloader = HostUpdateDownloader(directory) { url ->
            if (url.host == "github.com") Response(url, ByteArray(0), "https://release-assets.githubusercontent.com/file?token=1") else Response(url, body)
        }
        File(directory, "v1.0.apk").writeText("older download")
        assertNull(downloader.existing(release()))
        var last = 0L
        val file = downloader.download(release()) { last = it }
        assertArrayEquals(body, file.readBytes())
        assertEquals(body.size.toLong(), last)
        assertEquals(file, downloader.existing(release()))
        assertEquals(listOf(file.name), directory.list()!!.toList())
        file.appendText("x")
        assertNull(downloader.existing(release()))
    }

    @Test fun mismatchedOversizedForeignAndStoppedDownloadsLeaveNothing() {
        val plain = HostUpdateDownloader(directory) { Response(it, body) }
        val foreign = HostUpdateDownloader(directory) { Response(it, ByteArray(0), "https://evil.example/x.apk") }
        assertTrue(runCatching { plain.download(release(digest = "0".repeat(64))) {} }.isFailure)
        assertTrue(runCatching { plain.download(release(size = 100)) {} }.isFailure)
        assertTrue(runCatching { plain.download(release(size = body.size + 1L)) {} }.isFailure)
        assertTrue(runCatching { foreign.download(release()) {} }.isFailure)
        val stop = IllegalStateException()
        assertSame(stop, runCatching { plain.download(release()) { throw stop } }.exceptionOrNull())
        assertEquals(0, directory.list()!!.size)
    }

    @Test fun notesKeepSectionsAndDropInstallation() {
        val lines = ReleaseNotes.parse("## AI\n\n- **No limit:** see [docs](https://x) and `code`.\n* Second\n\n## Empty\n## Installation\n\nDownload it.\n\n## Fixes\n- Third")
        assertEquals(listOf(ReleaseNotes.Line(true, "AI"), ReleaseNotes.Line(false, "**No limit:** see docs and code."), ReleaseNotes.Line(false, "Second"),
            ReleaseNotes.Line(true, "Fixes"), ReleaseNotes.Line(false, "Third")), lines)
        assertTrue(ReleaseNotes.parse("").isEmpty())
    }

    @Test fun devChangesComparePublishedBuilds() {
        val urls = mutableListOf<String>()
        val checker = VersionUpdateChecker { urls += it.toString()
            Response(it, """{"status":"ahead","total_commits":2,"commits":[{"commit":{"message":"First\n\nbody"}},{"commit":{"message":"Second"}}],"files":[]}""".toByteArray()) }
        val changes = checker.devChanges(30, VersionUpdateChecker.Release("dev-31", "page", 31, "dev-31"))
        assertEquals(listOf("https://api.github.com/repos/javiercmh/appapp/compare/dev-30...dev-31"), urls)
        assertEquals(listOf("• Second", "• First"), changes)
    }
}
