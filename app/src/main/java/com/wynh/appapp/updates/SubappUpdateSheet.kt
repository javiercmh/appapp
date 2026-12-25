package com.wynh.appapp.updates

import android.graphics.Bitmap
import android.text.SpannableStringBuilder
import android.graphics.Typeface
import android.text.style.BulletSpan
import android.text.style.StyleSpan
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import com.wynh.appapp.R
import com.wynh.appapp.databinding.SheetSubappUpdateBinding
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** An installed app and the update a check found for it. */
class SubappUpdate(val record: SubappRecord, val available: VersionUpdateChecker.PublishedVersion, name: String?, val icon: Bitmap?) {
    val name: String = name ?: runCatching {
        com.google.gson.JsonParser.parseString(java.io.File(record.workspaceDir, "manifest.json").readText()).asJsonObject.get("name").asString
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Subapp"
    val installedVersion: String = WorkspaceUpdater(record.directory).currentVersion().orEmpty()
}

object SubappUpdateUi {
    fun progress(status: SubappUpdateQueue.Status, bar: LinearProgressIndicator, text: TextView) {
        val fraction = when (status) {
            is SubappUpdateQueue.Status.Running -> status.fraction
            else -> 0f
        }
        bar.setProgressCompat(((fraction ?: 1f) * bar.max).toInt(), false)
        text.setText(when {
            status is SubappUpdateQueue.Status.Waiting -> R.string.subapp_update_waiting
            fraction == null -> R.string.subapp_update_installing
            else -> R.string.subapp_update_downloading
        })
    }

    internal fun icon(view: ShapeableImageView, icon: Bitmap?) {
        view.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setAllCorners(CornerFamily.ROUNDED, view.resources.displayMetrics.density * 12f).build()
        if (icon != null) view.setImageBitmap(icon) else view.setImageResource(R.mipmap.ic_launcher_round)
    }

    /** "• " lines become bullets and "+ " lines stay plain; any other line is a release-note version heading, in bold. */
    internal fun bullets(view: TextView, lines: List<String>) {
        val gap = (10 * view.resources.displayMetrics.density).toInt()
        view.text = SpannableStringBuilder().apply {
            lines.forEachIndexed { index, line ->
                if (index > 0) append("\n")
                val start = length
                append(line.removePrefix("• "))
                when {
                    line.startsWith("• ") -> setSpan(BulletSpan(gap), start, length, 0)
                    !line.startsWith("+ ") -> setSpan(StyleSpan(Typeface.BOLD), start, length, 0)
                }
            }
        }
    }

    internal fun sheet(activity: AppCompatActivity, content: android.view.View) =
        BottomSheetDialog(activity, R.style.ThemeOverlay_AppApp_BottomSheetDialog).apply {
            setContentView(content)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
        }
}

/** One app's update: what's new, anything to be warned about, and a single Update button. Closing it changes nothing. */
class SubappUpdateSheet(
    private val activity: AppCompatActivity, private val update: SubappUpdate, private val queue: SubappUpdateQueue,
    downloader: GitHubUpdateDownloader, private val gone: () -> Unit,
) {
    private val view = SheetSubappUpdateBinding.inflate(activity.layoutInflater)
    private val controller = UpdateController(activity, update.record, downloader)
    private val sheet = SubappUpdateUi.sheet(activity, view.root)
    private var job: Job? = null
    private var pending: UpdateController.Pending? = null

    fun show(): BottomSheetDialog {
        val available = update.available
        SubappUpdateUi.icon(view.subappUpdateIcon, update.icon)
        view.subappUpdateTitle.text = activity.getString(R.string.subapp_update_title, update.name, available.version)
        view.subappUpdateInstalled.text = if (available.version == update.installedVersion) activity.getString(R.string.subapp_update_same_version)
            else activity.getString(R.string.subapp_update_installed, update.installedVersion)
        view.subappUpdateDetailsToggle.setOnClickListener {
            val open = !view.subappUpdateDetails.isVisible
            view.subappUpdateDetails.isVisible = open
            view.subappUpdateDetailsToggle.setText(if (open) R.string.subapp_update_hide_details else R.string.subapp_update_details)
        }
        // The check already read the changes, so they show at once.
        val known = SubappUpdateIndicators.of(activity).details(update.record.id, available, WorkspaceUpdater(update.record.directory).installed()?.commit)
        if (known != null) notes(known.pkg, known.comparison) else view.subappUpdateNotes.setText(R.string.host_update_notes_loading)
        load()
        sheet.setOnDismissListener { job?.cancel(); pending?.staged?.deleteRecursively() }
        sheet.show()
        return sheet
    }

    private fun load() {
        view.subappUpdateAction.isEnabled = false
        view.subappUpdateAction.setText(R.string.subapp_update_action)
        view.subappUpdateError.isVisible = false
        job = activity.lifecycleScope.launch {
            try {
                val offer = controller.prepareAvailable(update.available)
                if (offer is UpdateController.Offer.Ready) ready(offer.update) else { sheet.dismiss(); gone() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                view.subappUpdateError.text = UpdateReviewCopy.checkFailure(e, update.available.source)
                view.subappUpdateError.isVisible = true
                view.subappUpdateAction.setText(R.string.subapp_update_retry)
                view.subappUpdateAction.isEnabled = true
                view.subappUpdateAction.setOnClickListener { load() }
            }
        }
    }

    private fun ready(value: UpdateController.Pending) {
        pending = value
        notes(value.pkg, value.comparison)
        val warnings = controller.warnings(value)
        // The pending-App² advice is shown with the warnings but never holds the update back.
        val shown = listOfNotNull(controller.hostAdvice()) + warnings
        view.subappUpdateWarningCard.isVisible = shown.isNotEmpty()
        view.subappUpdateWarning.text = shown.joinToString("\n\n")
        view.subappUpdateFacts.text = listOf(value.source.display,
            activity.getString(R.string.subapp_update_backup)).joinToString("\n")
        view.subappUpdateDetailsToggle.isVisible = true
        view.subappUpdateAction.text = controller.confirmLabel(value)
        view.subappUpdateAction.isEnabled = true
        view.subappUpdateAction.setOnClickListener { install(value) }
    }

    private fun install(value: UpdateController.Pending) {
        pending = null // the queue owns the staged files now
        queue.enqueue(controller.installation(value))
        sheet.dismiss()
    }

    private fun notes(pkg: UpdatePackage, comparison: Comparison?) {
        val lines = UpdateReviewCopy.whatsNew(pkg, WorkspaceUpdater(update.record.directory).currentVersion(), comparison)
        if (lines.isEmpty()) { view.subappUpdateNotes.setText(R.string.host_update_notes_missing); return }
        // Hiding a single line behind a button of the same height gains nothing.
        val short = if (lines.size > SHORT + 1) lines.take(SHORT) else lines
        SubappUpdateUi.bullets(view.subappUpdateNotes, short)
        view.subappUpdateMore.isVisible = short.size < lines.size
        view.subappUpdateMore.text = activity.getString(R.string.subapp_update_more, lines.size - short.size)
        view.subappUpdateMore.setOnClickListener {
            SubappUpdateUi.bullets(view.subappUpdateNotes, lines)
            view.subappUpdateMore.isVisible = false
        }
    }

    private companion object { const val SHORT = 3 }
}
