package com.wynh.appapp.updates

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.format.Formatter
import android.text.style.BulletSpan
import android.text.style.StyleSpan
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.R
import com.wynh.appapp.databinding.SheetHostUpdateBinding
import com.wynh.appapp.updates.HostUpdateController.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What's new in an App² release, its download, and the hand-over to Android's installer. */
class HostUpdateSheet(
    private val activity: AppCompatActivity,
    private val release: VersionUpdateChecker.Release,
    private val checker: VersionUpdateChecker = VersionUpdateChecker(),
    private val uiContext: android.content.Context = activity,
    /** Download at once and continue to the installer ("Update both"). */
    private val installNow: Boolean = false,
) {
    private val controller = ViewModelProvider(activity)[HostUpdateController::class.java]
    private val view = SheetHostUpdateBinding.inflate(android.view.LayoutInflater.from(uiContext))

    fun show(): BottomSheetDialog {
        val sheet = BottomSheetDialog(uiContext, R.style.ThemeOverlay_AppApp_BottomSheetDialog)
        sheet.setContentView(view.root)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true

        val installed = BuildConfig.VERSION_CODE.toLong()
        val size = release.apk?.let { Formatter.formatShortFileSize(activity, it.size) }
        view.hostUpdateTitle.text = release.devBuild?.let { uiContext.getString(R.string.host_update_title_dev, it) }
            ?: uiContext.getString(R.string.host_update_title, release.version)
        view.hostUpdateInstalled.text = listOfNotNull(
            if (release.devBuild != null) uiContext.getString(R.string.host_update_installed_dev, installed)
            else uiContext.getString(R.string.host_update_installed, BuildConfig.VERSION_NAME), size).joinToString("  ·  ")
        view.hostUpdateLink.setText(if (release.devBuild != null) R.string.host_update_all_changes else R.string.host_update_release_notes)
        view.hostUpdateLink.setOnClickListener {
            openPage(if (release.devBuild != null) "https://github.com/javiercmh/appapp/compare/dev-$installed...${release.tag}" else release.url)
        }
        view.hostUpdateCancel.setOnClickListener { controller.cancel() }

        val notes = activity.lifecycleScope.launch { showNotes(installed) }
        controller.select(release)
        if (installNow && release.apk != null) controller.download()
        val states = activity.lifecycleScope.launch {
            var downloading = false
            controller.state.collect { state ->
                render(state)
                // Finishing in front of the user continues to the installer; otherwise the button does.
                if (state is State.Ready && downloading && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) install(state.apk)
                downloading = state is State.Downloading
            }
        }
        sheet.setOnDismissListener { notes.cancel(); states.cancel() }
        sheet.show()
        return sheet
    }

    private suspend fun showNotes(installed: Long) {
        val lines = if (release.devBuild == null) ReleaseNotes.parse(release.notes) else {
            view.hostUpdateNotes.setText(R.string.host_update_notes_loading)
            try { withContext(Dispatchers.IO) { checker.devChanges(installed, release) }.map { ReleaseNotes.Line(false, it.removePrefix("• ")) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
        }
        view.hostUpdateNotes.text = if (lines.isEmpty()) uiContext.getString(R.string.host_update_notes_missing) else format(lines)
    }

    private fun format(lines: List<ReleaseNotes.Line>): CharSequence {
        val text = SpannableStringBuilder()
        val gap = (10 * activity.resources.displayMetrics.density).toInt()
        lines.forEachIndexed { index, line ->
            if (index > 0) text.append(if (line.heading) "\n\n" else "\n")
            val start = text.length
            if (line.heading) {
                text.append(line.text)
                text.setSpan(StyleSpan(Typeface.BOLD), start, text.length, 0)
            } else {
                line.text.split("**").forEachIndexed { part, value ->
                    val from = text.length
                    text.append(value)
                    if (part % 2 == 1) text.setSpan(StyleSpan(Typeface.BOLD), from, text.length, 0)
                }
                text.setSpan(BulletSpan(gap), start, text.length, 0)
            }
        }
        return text
    }

    private fun render(state: State) {
        val downloading = state as? State.Downloading
        val apk = release.apk
        view.hostUpdateProgressGroup.isVisible = downloading != null
        view.hostUpdateAction.isVisible = downloading == null
        view.hostUpdateError.isVisible = state is State.Failed
        if (downloading != null && apk != null) {
            view.hostUpdateProgress.progress = (downloading.bytes * 100 / apk.size).toInt()
            view.hostUpdateStatus.text = uiContext.getString(R.string.host_update_downloading,
                Formatter.formatShortFileSize(activity, downloading.bytes), Formatter.formatShortFileSize(activity, apk.size))
        }
        view.hostUpdateAction.setText(when {
            apk == null -> R.string.host_update_open_page
            state is State.Ready -> R.string.host_update_install
            state is State.Failed -> R.string.host_update_retry
            else -> R.string.host_update_download
        })
        view.hostUpdateAction.setOnClickListener {
            when {
                apk == null -> openPage(release.url)
                state is State.Ready -> install(state.apk)
                else -> controller.download()
            }
        }
    }

    private fun install(apk: File) = HostUpdateController.install(activity, apk, release)

    private fun openPage(url: String) = HostUpdateController.openPage(activity, url)
}
