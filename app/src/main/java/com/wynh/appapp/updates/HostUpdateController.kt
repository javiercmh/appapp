package com.wynh.appapp.updates

import android.app.Application
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The App² update download. It outlives the sheet, so closing the sheet does not stop it. */
class HostUpdateController(application: Application) : AndroidViewModel(application) {
    sealed interface State {
        data object Idle : State
        data class Downloading(val bytes: Long) : State
        data class Ready(val apk: File) : State
        data object Failed : State
    }

    private val directory = File(application.cacheDir, "host-update")
    /** Replaced by tests. */
    internal var downloader = HostUpdateDownloader(directory)
    internal var validate: (File) -> Boolean = ::isUpdate
    private val mutable = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutable
    private var release: VersionUpdateChecker.Release? = null
    private var job: Job? = null

    /** Selects the release to show. A download of another release stops; a finished one is found again. */
    fun select(next: VersionUpdateChecker.Release) {
        val ready = mutable.value as? State.Ready
        if (next == release && (ready == null || ready.apk.isFile)) return
        cancel()
        release = next
        job = viewModelScope.launch {
            val found = withContext(Dispatchers.IO) { downloader.existing(next)?.takeIf { validate(it) } }
            if (found != null) mutable.value = State.Ready(found)
        }
    }

    fun download() {
        val target = release ?: return
        if (mutable.value is State.Downloading) return
        job?.cancel()
        mutable.value = State.Downloading(0)
        job = viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    var reported = 0L
                    // A verified earlier download is used again ("Update both" starts here directly).
                    downloader.existing(target)?.takeIf { validate(it) } ?: downloader.download(target) { bytes ->
                        ensureActive()
                        if (bytes - reported >= 64 * 1024) { reported = bytes; mutable.value = State.Downloading(bytes) }
                    }.also { if (!validate(it)) { it.delete(); error("Not an update for this app") } }
                }
                mutable.value = State.Ready(file)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutable.value = State.Failed }
        }
    }

    fun cancel() {
        job?.cancel()
        mutable.value = State.Idle
    }

    /** Android verifies the signature when installing; this catches a wrong file before that. */
    @Suppress("DEPRECATION")
    private fun isUpdate(apk: File): Boolean {
        val packages = getApplication<Application>().packageManager
        val name = getApplication<Application>().packageName
        val info = packages.getPackageArchiveInfo(apk.path, 0) ?: return false
        return info.packageName == name && PackageInfoCompat.getLongVersionCode(info) > PackageInfoCompat.getLongVersionCode(packages.getPackageInfo(name, 0))
    }

    companion object {
        /** The newer App² release the last check found, whether or not its banner was dismissed. */
        fun pending(context: android.content.Context): VersionUpdateChecker.Release? {
            val dev = com.wynh.appapp.BuildConfig.BUILD_TYPE == "dev"
            return com.wynh.appapp.settings.AppSettingsManager(context).cachedHostUpdate()?.takeIf {
                runCatching { it.isNewer(com.wynh.appapp.BuildConfig.VERSION_NAME, com.wynh.appapp.BuildConfig.VERSION_CODE.toLong(), dev) }.getOrDefault(false)
            }
        }

        fun title(context: android.content.Context, release: VersionUpdateChecker.Release): String =
            release.devBuild?.let { context.getString(com.wynh.appapp.R.string.host_update_title_dev, it) }
                ?: context.getString(com.wynh.appapp.R.string.host_update_title, release.version)

        fun adviceFor(context: android.content.Context, release: VersionUpdateChecker.Release): String =
            context.getString(com.wynh.appapp.R.string.subapp_update_host_advice, title(context, release))

        /** Removes a download left from before the running version was installed. */
        fun removeInstalled(application: Application) {
            val updated = runCatching { application.packageManager.getPackageInfo(application.packageName, 0).lastUpdateTime }.getOrNull() ?: return
            File(application.cacheDir, "host-update").listFiles()?.forEach { if (it.lastModified() < updated) it.delete() }
        }
    }
}
