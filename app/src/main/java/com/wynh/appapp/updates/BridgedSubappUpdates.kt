package com.wynh.appapp.updates

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.SubappRuntimeActivity
import com.wynh.appapp.settings.AppSettingsManager
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * App²'s [SubappUpdateApi]: [UpdateController]'s check, review data and install, and [HostUpdateController]'s
 * download, for a subapp that draws its own update screens. A reviewed update waits under a token until it is
 * installed or replaced by a newer review; its staged files are deleted then.
 */
class BridgedSubappUpdates(private val activity: AppCompatActivity, private val record: SubappRecord) : SubappUpdateApi {
    private val controller get() = UpdateController(activity, record)
    private val settings get() = AppSettingsManager(activity)
    private val checker = VersionUpdateChecker()
    private val devBuild = BuildConfig.BUILD_TYPE == "dev"

    override suspend fun review(): JsonObject {
        if ((activity.application as com.wynh.appapp.ai.AppAiApplication).ai.hasRequest(record.id))
            throw UpdateApiException("ai_active", "Finish and save or cancel the AI request before updating.")
        val updates = controller
        return when (val offer = updates.prepareLatest()) {
            is UpdateController.Offer.Ready -> {
                val token = UUID.randomUUID().toString()
                store(token, offer.update)
                updates.reviewJson(offer.update).apply { addProperty("status", "available"); addProperty("token", token) }
            }
            else -> JsonObject().apply {
                addProperty("status", "up_to_date")
                WorkspaceUpdater(record.directory).currentVersion()?.let { addProperty("version", it) }
            }
        }
    }

    override suspend fun install(token: String, progress: (String, Float?) -> Unit): JsonObject {
        val update = synchronized(pending) { pending[record.id]?.takeIf { it.first == token }?.also { pending.remove(record.id) } }?.second
            ?: throw UpdateApiException("expired", "Review the update again.")
        return controller.installNow(update, progress)
    }

    override fun takeResult(): JsonObject = synchronized(results) { results.remove(record.id) } ?: JsonObject().apply { addProperty("none", true) }

    override suspend fun hostReview(): JsonObject {
        val release = try { withContext(Dispatchers.IO) { checker.hostRelease(devBuild) } }
            catch (e: Exception) { throw UpdateApiException("offline", e.message ?: "Couldn't check for App² updates.") }
            ?.takeIf { it.isNewer(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), devBuild) }
        settings.setCachedHostUpdate(release)
        if (release == null) return JsonObject().apply { addProperty("available", false); addProperty("installed", BuildConfig.VERSION_NAME) }
        val notes = JsonArray()
        val lines = if (release.devBuild == null) ReleaseNotes.parse(release.notes)
            else runCatching { withContext(Dispatchers.IO) { checker.devChanges(BuildConfig.VERSION_CODE.toLong(), release) } }
                .getOrDefault(emptyList()).map { ReleaseNotes.Line(false, it.removePrefix("• ")) }
        lines.forEach { line -> notes.add(JsonObject().apply { addProperty("heading", line.heading); addProperty("text", line.text) }) }
        return JsonObject().apply {
            addProperty("available", true)
            addProperty("version", release.version)
            release.devBuild?.let { addProperty("devBuild", it) }
            addProperty("installed", BuildConfig.VERSION_NAME)
            release.apk?.let { addProperty("size", it.size) }
            add("notes", notes)
        }
    }

    override suspend fun installHost(progress: (String, Float?) -> Unit): JsonObject {
        val release = settings.cachedHostUpdate()
            ?.takeIf { it.isNewer(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), devBuild) }
            ?: throw UpdateApiException("expired", "Review the App² update again.")
        val apk = release.apk ?: throw UpdateApiException("no_package", "This App² release has no package to install.")
        val downloads = ViewModelProvider(activity)[HostUpdateController::class.java]
        downloads.select(release)
        if (downloads.state.value !is HostUpdateController.State.Ready) downloads.download()
        progress("download", 0f)
        val done = downloads.state.first { state ->
            if (state is HostUpdateController.State.Downloading) progress("download", state.bytes.toFloat() / apk.size)
            state is HostUpdateController.State.Ready || state is HostUpdateController.State.Failed || state is HostUpdateController.State.Idle
        }
        val file = (done as? HostUpdateController.State.Ready)?.apk ?: throw UpdateApiException("download_failed", "Couldn't download the App² update.")
        // Android's package installer asks for the install permission if needed and confirms; that is the system's screen.
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { activity.startActivity(intent) }
        catch (_: ActivityNotFoundException) { throw UpdateApiException("no_installer", "No package installer is available.") }
        return JsonObject().apply { addProperty("installing", true) }
    }

    override fun setAutoCheck(enabled: Boolean) { settings.autoCheckUpdates = enabled }

    override fun pageDrawsUpdates() { (activity as? SubappRuntimeActivity)?.pageDrawsUpdates() }

    private fun store(token: String, update: UpdateController.Pending) {
        val previous = synchronized(pending) { pending.put(record.id, token to update) }
        previous?.second?.staged?.deleteRecursively()
    }

    internal companion object {
        /** One reviewed update per app; process-wide, so it survives the activity's recreation. */
        private val pending = mutableMapOf<String, Pair<String, UpdateController.Pending>>()
        /** The outcome of an install, read once by the page after the reload it caused. */
        private val results = mutableMapOf<String, JsonObject>()

        fun recordResult(appId: String, outcome: JsonObject) { synchronized(results) { results[appId] = outcome } }
        fun recordFailure(appId: String, failure: UpdateApiException) = recordResult(appId, JsonObject().apply {
            add("error", JsonObject().apply { addProperty("code", failure.code); addProperty("message", failure.message.orEmpty()) })
        })
    }
}
