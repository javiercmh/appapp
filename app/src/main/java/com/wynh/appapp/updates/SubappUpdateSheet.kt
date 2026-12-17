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
import com.wynh.appapp.databinding.ItemSubappUpdateBinding
import com.wynh.appapp.databinding.SheetSubappUpdateBinding
import com.wynh.appapp.databinding.SheetSubappUpdatesBinding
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
    /** "Update both": install as soon as it is ready unless a warning needs the user's decision. */
    private val installUnlessWarned: Boolean = false,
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
        view.subappUpdateFacts.text = listOf(value.source.display, UpdateReviewCopy.permissionSummary(controller.granted()),
            activity.getString(R.string.subapp_update_backup)).joinToString("\n")
        view.subappUpdateDetailsToggle.isVisible = true
        view.subappUpdateAction.text = controller.confirmLabel(value)
        view.subappUpdateAction.isEnabled = true
        view.subappUpdateAction.setOnClickListener { install(value) }
        if (installUnlessWarned && warnings.isEmpty()) install(value)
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

/**
 * Several apps' updates in one list. An update with warnings, or one that can only be described by
 * downloading it, is never installed from here: its button opens its own [SubappUpdateSheet].
 */
class SubappUpdatesSheet(
    private val activity: AppCompatActivity, private val updates: List<SubappUpdate>, private val queue: SubappUpdateQueue,
    private val downloader: GitHubUpdateDownloader, private val gone: () -> Unit, private val review: (SubappRecord) -> Unit,
) {
    private enum class Phase { LOADING, READY, REVIEW, DONE }
    private inner class Row(val update: SubappUpdate) {
        val view = ItemSubappUpdateBinding.inflate(activity.layoutInflater)
        val controller = UpdateController(activity, update.record, downloader)
        var phase = Phase.LOADING
        var pending: UpdateController.Pending? = null
        var wasActive = false
    }
    private val view = SheetSubappUpdatesBinding.inflate(activity.layoutInflater)
    private val sheet = SubappUpdateUi.sheet(activity, view.root)
    private val rows = updates.map(::Row)

    fun show(): BottomSheetDialog {
        rows.forEach { row ->
            val update = row.update
            SubappUpdateUi.icon(row.view.updateIcon, update.icon)
            row.view.updateName.text = update.name
            row.view.updateVersions.text = if (update.available.version == update.installedVersion) activity.getString(R.string.subapp_update_same_version)
                else activity.getString(R.string.subapp_update_versions, update.installedVersion, update.available.version)
            row.view.updateNotesToggle.setOnClickListener { row.view.updateNotes.isVisible = !row.view.updateNotes.isVisible }
            row.view.updateAction.setOnClickListener {
                if (row.phase == Phase.READY) start(row) else { sheet.dismiss(); review(update.record) }
            }
            view.updatesList.addView(row.view.root)
        }
        HostUpdateController.pending(activity)?.let {
            view.updatesHostNote.text = activity.getString(R.string.subapp_updates_host_advice, HostUpdateController.title(activity, it))
            view.updatesHostNote.isVisible = true
        }
        view.updatesAll.setOnClickListener { startable().forEach(::start) }
        val load = activity.lifecycleScope.launch { rows.forEach { prepare(it) } }
        val states = activity.lifecycleScope.launch { queue.state.collect { render() } }
        sheet.setOnDismissListener { load.cancel(); states.cancel() }
        sheet.show()
        return sheet
    }

    private suspend fun prepare(row: Row) {
        val offer = try { row.controller.prepareAvailable(row.update.available, allowDownload = false) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { UpdateController.Offer.NeedsDownload }
        when (offer) {
            is UpdateController.Offer.Ready -> {
                row.pending = offer.update
                row.phase = if (row.controller.warnings(offer.update).isEmpty()) Phase.READY else Phase.REVIEW
                val notes = UpdateReviewCopy.whatsNew(offer.update.pkg, WorkspaceUpdater(row.update.record.directory).currentVersion(), offer.update.comparison)
                SubappUpdateUi.bullets(row.view.updateNotes, notes)
                row.view.updateNotesToggle.isVisible = notes.isNotEmpty()
            }
            UpdateController.Offer.NeedsDownload -> row.phase = Phase.REVIEW
            UpdateController.Offer.None -> { row.phase = Phase.DONE; row.view.root.isVisible = false; gone() }
        }
        render()
    }

    private fun startable() = rows.filter { it.phase == Phase.READY && !queue.isActive(it.update.record.id) }

    private fun start(row: Row) { row.pending?.let { queue.enqueue(row.controller.installation(it)) } }

    private fun render() {
        val state = queue.state.value
        rows.forEach { row ->
            val status = state.apps[row.update.record.id]
            val active = status?.active == true
            if (row.wasActive && status == null) row.phase = Phase.DONE
            // Trying again goes through the app's own sheet, which prepares the update afresh.
            if (status is SubappUpdateQueue.Status.Failed) row.phase = Phase.REVIEW
            row.wasActive = active
            val v = row.view
            val asksReview = row.phase == Phase.REVIEW
            v.updateAction.isVisible = !active && row.phase != Phase.DONE
            v.updateAction.isEnabled = row.phase != Phase.LOADING
            v.updateAction.setText(if (asksReview) R.string.updates_snackbar_review else R.string.subapp_update_action)
            v.updateAction.contentDescription = activity.getString(if (asksReview) R.string.subapp_update_review_for else R.string.subapp_update_action_for, row.update.name)
            v.updateDone.isVisible = row.phase == Phase.DONE
            if (row.phase == Phase.DONE) { v.updateNotesToggle.isVisible = false; v.updateNotes.isVisible = false }
            v.updateBar.isVisible = active
            if (active) SubappUpdateUi.progress(status, v.updateBar, v.updateMessage)
            else if (status is SubappUpdateQueue.Status.Failed) v.updateMessage.text = status.message
            else if (asksReview) v.updateMessage.setText(R.string.subapp_update_needs_review)
            v.updateMessage.isVisible = active || asksReview
        }
        view.updatesAll.isVisible = startable().size > 1
    }
}
