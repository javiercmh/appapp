package com.wynh.appapp.updates

import android.text.format.Formatter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.R
import com.wynh.appapp.databinding.ItemSubappUpdateBinding
import com.wynh.appapp.databinding.SheetSubappUpdatesBinding
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Everything that can be updated, ticked, behind one Update button, like a standalone app's update
 * sheet. With an App² update ([host]) that installs first and the ticked apps follow once App² has
 * restarted ([ChainedUpdate]). An update with warnings, or one that can only be described by
 * downloading it, is never installed from here: its button opens its own [SubappUpdateSheet].
 */
class UpdatesSheet(
    private val activity: AppCompatActivity,
    private val host: VersionUpdateChecker.Release?,
    /** Waits for a running check, so an early tap does not leave apps out. */
    private val find: suspend () -> List<SubappUpdate>,
    private val queue: SubappUpdateQueue,
    private val downloader: GitHubUpdateDownloader,
    private val gone: () -> Unit,
    private val review: (SubappRecord) -> Unit,
    /** Apps chosen before App² restarted: each starts as soon as it is ready without a warning. */
    private val autoStart: Set<String> = emptySet(),
    private val checker: VersionUpdateChecker = VersionUpdateChecker(),
) {
    private enum class Phase { LOADING, READY, AFTER_HOST, REVIEW, DONE }
    private inner class Row(val update: SubappUpdate) {
        val view = ItemSubappUpdateBinding.inflate(activity.layoutInflater)
        val controller = UpdateController(activity, update.record, downloader)
        var phase = Phase.LOADING
        var pending: UpdateController.Pending? = null
        var wasActive = false
        var notes = emptyList<String>()
    }
    private val view = SheetSubappUpdatesBinding.inflate(activity.layoutInflater)
    private val sheet = SubappUpdateUi.sheet(activity, view.root)
    private val hostController = ViewModelProvider(activity)[HostUpdateController::class.java]
    private val hostRow = host?.let { ItemSubappUpdateBinding.inflate(activity.layoutInflater) }
    private val chained = ChainedUpdate.of(activity)
    private var rows = emptyList<Row>()
    private var hostNotes = emptyList<String>()
    private var found = false
    /** The App² download finished in front of the user; the installer opens once every row is prepared. */
    private var installWhenReady = false

    private val hostChosen get() = hostRow?.updateCheck?.isChecked == true

    fun show(): BottomSheetDialog {
        view.updatesIcon.isVisible = host != null
        view.updatesName.text = if (host != null) activity.getString(R.string.app_name) else activity.getString(R.string.subapp_update_list_title)
        view.updatesMeta.isVisible = host != null
        view.updatesMeta.text = activity.getString(R.string.updates_sheet_version, BuildConfig.VERSION_NAME)
        hostRow?.let { row ->
            val release = host!!
            row.updateCheck.text = HostUpdateController.title(activity, release)
            row.updateCheck.isChecked = true
            row.updateNote.text = release.apk?.let { activity.getString(R.string.updates_sheet_host_note, Formatter.formatShortFileSize(activity, it.size)) }
                ?: activity.getString(R.string.host_update_open_page)
            row.updateCheck.setOnCheckedChangeListener { _, _ -> render() }
            view.updatesList.addView(row.root)
            hostController.select(release)
        }
        view.updatesAll.setOnClickListener { update() }
        view.updatesLater.setOnClickListener { sheet.cancel() }
        view.updatesCancel.setOnClickListener { chained.clear(); hostController.cancel() }
        view.updatesNotesToggle.setOnClickListener { view.updatesNotes.isVisible = !view.updatesNotes.isVisible }
        // Closing it declines what has not started. A rebuilt screen dismisses without cancelling.
        sheet.setOnCancelListener {
            if (host != null) chained.clear() else autoStart.forEach { if (!queue.isActive(it)) chained.done(it) }
        }
        val load = activity.lifecycleScope.launch {
            rows = find().map(::Row)
            rows.forEach { row -> addRow(row) }
            found = true
            (autoStart - rows.map { it.update.record.id }.toSet()).forEach(chained::done)
            // Everything chosen before the restart is already updated or gone.
            if (autoStart.isNotEmpty() && rows.isEmpty()) sheet.dismiss()
            render()
            rows.forEach { prepare(it) }
            installIfReady()
        }
        val notes = host?.let { activity.lifecycleScope.launch { loadHostNotes(it) } }
        val states = activity.lifecycleScope.launch { queue.state.collect { render() } }
        val hostStates = host?.let {
            activity.lifecycleScope.launch {
                var downloading = false
                hostController.state.collect { state ->
                    render()
                    // Finishing in front of the user continues to the installer; otherwise the button does.
                    if (state is HostUpdateController.State.Ready && downloading) { installWhenReady = true; installIfReady() }
                    downloading = state is HostUpdateController.State.Downloading
                }
            }
        }
        sheet.setOnDismissListener { load.cancel(); notes?.cancel(); states.cancel(); hostStates?.cancel() }
        render()
        sheet.show()
        return sheet
    }

    /** Goes through [update], so the apps ticked now are the ones remembered, also after reopening the sheet. */
    private fun installIfReady() {
        if (!installWhenReady || !found || rows.any { it.phase == Phase.LOADING }) return
        installWhenReady = false
        if (hostChosen && hostController.state.value is HostUpdateController.State.Ready &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) update()
    }

    private fun addRow(row: Row) {
        val update = row.update
        row.view.updateCheck.text = activity.getString(R.string.subapp_update_title, update.name, update.available.version)
        row.view.updateCheck.isChecked = true
        row.view.updateCheck.setOnCheckedChangeListener { _, _ -> render() }
        row.view.updateAction.setOnClickListener { sheet.dismiss(); review(update.record) }
        view.updatesList.addView(row.view.root)
    }

    private suspend fun loadHostNotes(release: VersionUpdateChecker.Release) {
        val lines = if (release.devBuild == null) ReleaseNotes.parse(release.notes) else try {
            withContext(Dispatchers.IO) { checker.devChanges(BuildConfig.VERSION_CODE.toLong(), release) }.map { ReleaseNotes.Line(false, it.removePrefix("• ")) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { emptyList() }
        hostNotes = lines.map { (if (it.heading) "" else "• ") + it.text.replace("**", "") }
        render()
    }

    private suspend fun prepare(row: Row) {
        try {
            when (val offer = row.controller.prepareAvailable(row.update.available, allowDownload = false)) {
                is UpdateController.Offer.Ready -> {
                    row.pending = offer.update
                    row.phase = if (row.controller.warnings(offer.update).isEmpty()) Phase.READY else Phase.REVIEW
                    row.notes = UpdateReviewCopy.whatsNew(offer.update.pkg, WorkspaceUpdater(row.update.record.directory).currentVersion(), offer.update.comparison)
                }
                UpdateController.Offer.NeedsDownload -> row.phase = Phase.REVIEW
                UpdateController.Offer.None -> { row.phase = Phase.DONE; row.view.root.isVisible = false; gone() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: IncompatibleHostException) { row.phase = if (host != null) Phase.AFTER_HOST else Phase.REVIEW }
        catch (_: Exception) { row.phase = Phase.REVIEW }
        val id = row.update.record.id
        if (id in autoStart) {
            if (row.phase == Phase.READY) start(row) else chained.done(id)
        }
        render()
    }

    private fun start(row: Row) { row.pending?.let { queue.enqueue(row.controller.installation(it)) } }

    private fun chosen() = rows.filter {
        (it.phase == Phase.READY || (it.phase == Phase.AFTER_HOST && hostChosen)) &&
            it.view.updateCheck.isChecked && !queue.isActive(it.update.record.id)
    }

    private fun update() {
        val selected = chosen()
        if (!hostChosen) {
            chained.clear()
            selected.forEach(::start)
            return
        }
        chained.save(selected.map { it.update.record.id })
        val release = host!!
        val state = hostController.state.value
        when {
            release.apk == null -> HostUpdateController.openPage(activity, release.url)
            state is HostUpdateController.State.Ready -> HostUpdateController.install(activity, state.apk, release)
            else -> hostController.download()
        }
    }

    private fun render() {
        val state = queue.state.value
        val hostState = hostController.state.value
        val downloading = (hostState as? HostUpdateController.State.Downloading)?.takeIf { host != null }
        rows.forEach { row ->
            val status = state.apps[row.update.record.id]
            val active = status?.active == true
            if (row.wasActive && status == null) row.phase = Phase.DONE
            // Trying again goes through the app's own sheet, which prepares the update afresh.
            if (status is SubappUpdateQueue.Status.Failed) row.phase = Phase.REVIEW
            row.wasActive = active
            val v = row.view
            val asksReview = row.phase == Phase.REVIEW
            val selectable = row.phase == Phase.READY || (row.phase == Phase.AFTER_HOST && hostChosen)
            v.updateCheck.isEnabled = selectable && !active && downloading == null
            // An update that warns is never ticked here.
            if (asksReview) v.updateCheck.isChecked = false
            v.updateAction.isVisible = asksReview && !active
            v.updateAction.contentDescription = activity.getString(R.string.subapp_update_review_for, row.update.name)
            v.updateDone.isVisible = row.phase == Phase.DONE
            v.updateNote.setText(when {
                asksReview -> R.string.subapp_update_needs_review
                row.phase == Phase.AFTER_HOST && !hostChosen -> R.string.updates_sheet_needs_host
                hostChosen && row.phase != Phase.DONE && !active -> R.string.updates_sheet_after_host
                else -> R.string.updates_sheet_instant
            })
            v.updateNote.isVisible = !active && row.phase != Phase.DONE && status !is SubappUpdateQueue.Status.Failed
            v.updateBar.isVisible = active
            if (active) SubappUpdateUi.progress(status, v.updateBar, v.updateMessage)
            else if (status is SubappUpdateQueue.Status.Failed) v.updateMessage.text = status.message
            v.updateMessage.isVisible = active || status is SubappUpdateQueue.Status.Failed
        }

        hostRow?.updateCheck?.isEnabled = downloading == null
        val apk = host?.apk
        view.updatesProgressGroup.isVisible = downloading != null
        if (downloading != null && apk != null) {
            view.updatesProgress.progress = (downloading.bytes * 100 / apk.size).toInt()
            view.updatesStatus.text = activity.getString(R.string.host_update_downloading,
                Formatter.formatShortFileSize(activity, downloading.bytes), Formatter.formatShortFileSize(activity, apk.size))
        }
        view.updatesError.isVisible = host != null && hostState is HostUpdateController.State.Failed

        val loading = !found || rows.any { it.phase == Phase.LOADING }
        val ready = rows.count { it.phase != Phase.DONE } + (if (host != null) 1 else 0)
        // Nothing left to tap while the chosen apps are installing.
        val installing = !loading && !hostChosen && chosen().isEmpty() && rows.any { queue.isActive(it.update.record.id) }
        view.updatesState.text = when {
            !found -> activity.getString(R.string.updates_sheet_checking)
            installing -> activity.getString(R.string.updates_sheet_updating)
            ready == 0 -> activity.getString(R.string.updates_sheet_done)
            else -> activity.resources.getQuantityString(R.plurals.updates_sheet_ready, ready, ready)
        }
        view.updatesAll.isVisible = downloading == null && ready > 0 && !installing
        view.updatesAll.isEnabled = !loading && (hostChosen || chosen().isNotEmpty())
        view.updatesAll.setText(when {
            hostChosen && apk == null -> R.string.host_update_open_page
            hostChosen && hostState is HostUpdateController.State.Ready -> R.string.host_update_install
            hostChosen && hostState is HostUpdateController.State.Failed -> R.string.host_update_retry
            else -> R.string.subapp_update_action
        })
        view.updatesLater.setText(if (ready > 0 && !installing) R.string.updates_sheet_not_now else R.string.updates_sheet_close)

        val notes = (if (hostNotes.isEmpty()) emptyList() else listOf(HostUpdateController.title(activity, host!!)) + hostNotes) +
            rows.filter { it.notes.isNotEmpty() && it.phase != Phase.DONE }.flatMap { listOf(it.update.name) + it.notes }
        view.updatesNotesToggle.isVisible = notes.isNotEmpty()
        if (notes.isEmpty()) view.updatesNotes.isVisible = false
        SubappUpdateUi.bullets(view.updatesNotes, notes)
    }
}
