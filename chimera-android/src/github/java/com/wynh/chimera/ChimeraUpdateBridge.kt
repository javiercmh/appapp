package com.wynh.chimera

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wynh.appapp.updates.IncompatibleHostException
import com.wynh.appapp.updates.ReleaseNotes
import com.wynh.appapp.updates.SubappUpdateApi
import com.wynh.appapp.updates.UpdateApiException
import com.wynh.appapp.updates.VersionUpdateChecker
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class ChimeraUpdateBridge(
    private val activity: AppCompatActivity,
    private val record: SubappRecord,
) : SubappUpdateApi {
    private val updates = ChimeraUpdates(activity, record)

    private data class Offer(
        val token: String, val update: ChimeraUpdates.ContentUpdate, val installedCommit: String,
        val change: ChimeraUpdates.PublisherChange?, val staged: ChimeraUpdates.StagedContent?,
    )
    @Volatile private var offer: Offer? = null

    init {
        // The reviewed download is only useful to this page: drop it with the activity.
        activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { dropOffer() }
        })
    }

    private fun dropOffer() { offer?.staged?.discard(); offer = null }
    private var apkOffer: VersionUpdateChecker.Release? = null

    override suspend fun review(): JsonObject {
        dropOffer()
        val update = explained { updates.checkContent() } ?: return JsonObject().apply {
            addProperty("status", if (updates.status().linked) "up_to_date" else "not_linked")
            addProperty("version", updates.installedVersion())
        }
        val review = explained { updates.reviewContent(update) }
        if (activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.DESTROYED) {
            review.staged?.discard()
            throw CancellationException("Activity destroyed")
        }
        val token = UUID.randomUUID().toString()
        offer = Offer(token, update, review.installedCommit, review.publisherChange, review.staged)
        return JsonObject().apply {
            addProperty("status", "available")
            addProperty("token", token)
            addProperty("version", review.pkg.version)
            addProperty("installedVersion", review.installedVersion)
            addProperty("direction", if (review.pkg.version == review.installedVersion) "same" else "upgrade")
            addProperty("autoCheck", updates.autoCheck)
            add("source", JsonObject().apply {
                addProperty("owner", update.source.owner)
                addProperty("repository", update.source.repository)
                addProperty("branch", update.source.branch)
                addProperty("channel", if (updates.devInstall) "dev" else "stable")
            })
            // The same fields as App²'s own update review (`identityChange`, `otherRepository`). Allowed, but the page must warn.
            review.publisherChange?.let { change -> identityChange(this, change) }
            add("files", JsonObject().apply {
                add("added", strings(review.preview.added))
                add("changed", strings(review.preview.changed))
                add("removed", strings(review.preview.removed))
            })
            add("editedFiles", strings(review.preview.edited))
            add("releaseNotes", JsonArray().apply {
                review.pkg.whatsNew[review.pkg.version]?.let { lines ->
                    add(JsonObject().apply {
                        addProperty("version", review.pkg.version)
                        add("lines", strings(lines))
                    })
                }
            })
        }
    }

    override suspend fun install(token: String, progress: (String, Float?) -> Unit): JsonObject {
        val selected = offer?.takeIf { it.token == token }
            ?: throw UpdateApiException("expired", "Review the update again.")
        offer = null
        results.remove(record.id)
        return withContext(Dispatchers.IO) {
            try {
                val outcome = JsonObject().apply {
                    addProperty("updated", true)
                    addProperty("version", selected.update.version)
                }
                updates.applyContentAndReload(selected.update, selected.installedCommit, selected.change, selected.staged, progress = { done, total ->
                    progress("download", if (total > 0) done.toFloat() / total else null)
                }, installing = { progress("install", null) }, installed = { results[record.id] = outcome })
                outcome
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Couldn't install the content update."
                results[record.id] = JsonObject().apply {
                    add("error", JsonObject().apply {
                        addProperty("code", "install_failed")
                        addProperty("message", message)
                    })
                }
                throw UpdateApiException("install_failed", message)
            }
        }
    }

    override fun takeResult(): JsonObject = results.remove(record.id) ?: JsonObject().apply { addProperty("none", true) }

    override suspend fun hostReview(): JsonObject {
        apkOffer = null
        val release = explained { updates.checkApp() }
        apkOffer = release
        return JsonObject().apply {
            addProperty("available", release != null)
            addProperty("installed", BuildConfig.VERSION_NAME)
            addProperty("name", activity.applicationInfo.loadLabel(activity.packageManager).toString())
            if (release != null) {
                addProperty("version", release.version)
                release.devBuild?.let { addProperty("devBuild", it) }
                release.apk?.let { addProperty("size", it.size) }
                add("notes", JsonArray().apply {
                    ReleaseNotes.parse(release.notes).forEach { line ->
                        add(JsonObject().apply {
                            addProperty("heading", line.heading)
                            addProperty("text", line.text)
                        })
                    }
                })
            }
        }
    }

    override suspend fun installHost(progress: (String, Float?) -> Unit): JsonObject {
        val release = apkOffer ?: throw UpdateApiException("expired", "Review the app update again.")
        apkOffer = null
        val size = requireNotNull(release.apk).size
        val apk = withContext(Dispatchers.IO) {
            updates.downloadApp(release) { bytes -> progress("download", bytes.toFloat() / size) }
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            throw UpdateApiException("no_installer", "Couldn't open Android's package installer.")
        }
        return JsonObject().apply { addProperty("installing", true) }
    }

    /** Runs a check off the main thread and names its failure with App²'s codes, so the page can word it. */
    private suspend fun <T> explained(check: () -> T): T = withContext(Dispatchers.IO) {
        try {
            check()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw UpdateApiException(checkFailureCode(e), e.message.orEmpty())
        }
    }

    override fun setAutoCheck(enabled: Boolean) { updates.autoCheck = enabled }

    override fun pageDrawsUpdates() {
        (activity as? ChimeraMainActivity)?.let {
            it.pageDrawsUpdates = true
            it.hideUpdateBanner?.invoke()
        }
    }

    internal companion object {
        /** The codes App²'s `UpdateController` gives the same failures. */
        fun checkFailureCode(e: Exception): String {
            val message = e.message.orEmpty()
            return when {
                e is IncompatibleHostException -> "needs_host"
                "(422)" in message || "No commit found" in message || "Branch not found" in message -> "branch_not_found"
                "(404)" in message -> "repository_not_found"
                "(403)" in message || "(429)" in message -> "rate_limited"
                e is UnknownHostException || e is SocketTimeoutException || e is ConnectException -> "offline"
                else -> "failed"
            }
        }

        private val results = ConcurrentHashMap<String, JsonObject>()
        private fun identityChange(json: JsonObject, change: ChimeraUpdates.PublisherChange) {
            if (change.previousSource.owner != change.source.owner || change.previousSource.repository != change.source.repository)
                json.addProperty("otherRepository", true)
            json.add("identityChange", JsonObject().apply {
                if (change.previousAppId != change.appId) { addProperty("publisherFrom", change.previousAppId); addProperty("publisherTo", change.appId) }
                if (change.previousSource != change.source) { addProperty("sourceFrom", change.previousSource.display); addProperty("sourceTo", change.source.display) }
            })
        }
        private fun strings(values: List<String>) = JsonArray().apply { values.forEach { add(it) } }
    }
}
