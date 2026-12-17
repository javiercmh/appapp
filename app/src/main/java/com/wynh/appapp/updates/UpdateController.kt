package com.wynh.appapp.updates

import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import androidx.core.widget.doAfterTextChanged
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wynh.appapp.workspace.WorkspaceHistoryManager
import com.wynh.appapp.workspace.WorkspaceManager
import com.wynh.appapp.workspace.SubappRecord
import com.wynh.appapp.BuildConfig
import com.wynh.appapp.SubappSessionRegistry
import com.wynh.appapp.ai.AppAiApplication
import com.wynh.appapp.settings.AppSettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Shared native review flow for library and web callers. */
/** [downloader] reaches GitHub; tests replace it. */
class UpdateController(
    private val activity: AppCompatActivity, private val record: SubappRecord,
    private val downloader: GitHubUpdateDownloader = GitHubUpdateDownloader(activity.cacheDir),
    private val uiContext: android.content.Context = activity,
    private val onClosed: () -> Unit = {},
) {
    private val updater = WorkspaceUpdater(record.directory)
    private val ai get() = (activity.application as AppAiApplication).ai
    private val hostCompatibilityLevel = com.wynh.appapp.host.HostCompatibility.LEVEL.toLong()
    private var activeDialogs = 0
    private var closedNotified = false
    private fun finishFlow() {
        if (!closedNotified && activeDialogs == 0) {
            closedNotified = true
            onClosed()
        }
    }
    private fun error(e: Exception) {
        if (activity.isFinishing) { finishFlow(); return }
        showUpdateDialog("Update unavailable", e.message ?: "Update failed", primary = Action("Close") { it.dismiss() }, dismissLabel = null)
    }

    /** [installUnlessWarned]: install the checked update at once when nothing in it needs the user's attention ("Update both"). */
    fun open(installUnlessWarned: Boolean = false) {
        if (ai.hasRequest(record.id)) { error(IllegalStateException("Finish and save or cancel the AI request before updating.")); return }
        try {
            // A linked app checks its source right away; the result dialogs offer Change source.
            val old = updater.installed()
            if (old != null) check(old.source, installUnlessWarned)
            else {
                val suggested = runCatching { UpdatePackage.parse(File(record.workspaceDir, "manifest.json").readText()).source }.getOrNull()
                chooseSource("Link this app to GitHub", "Choose the publisher repository for this app. No files change until you review and confirm the update.", suggested)
            }
        } catch (e: Exception) { error(e) }
    }

    private fun changeSource(current: GitHubSource) = chooseSource("Change update source",
        "Choose the repository and branch this app follows, for example a dev branch. Nothing changes until you review and confirm an update from it.", current)

    /** Asks for a repository and branch, then checks that source. */
    private fun chooseSource(title: String, message: String, initial: GitHubSource?) {
        val repo = TextInputEditText(uiContext).apply { setSingleLine(); setText(initial?.let { "${it.owner}/${it.repository}" } ?: "") }
        val branch = TextInputEditText(uiContext).apply { setSingleLine(); setText(initial?.branch ?: "main") }
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val repoLayout = TextInputLayout(uiContext).apply {
            hint = "Repository (owner/repository)"
            addView(repo)
        }
        val branchLayout = TextInputLayout(uiContext).apply {
            hint = "Branch"
            addView(branch)
            endIconMode = TextInputLayout.END_ICON_CUSTOM
            setEndIconDrawable(com.wynh.appapp.R.drawable.ic_arrow_down)
            endIconContentDescription = "Choose a branch"
            setEndIconOnClickListener { pickBranch(repo, branch, repoLayout, this) }
        }
        repo.doAfterTextChanged { repoLayout.error = null }
        branch.doAfterTextChanged { branchLayout.error = null }
        val form = LinearLayout(uiContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding * 5 / 6, 0, padding * 5 / 6, padding / 2)
            addView(repoLayout)
            addView(branchLayout)
        }
        showUpdateDialog(title, message, content = form, primary = Action("Check for updates") { dialog ->
            val repository = repo.text.toString()
            try {
                parseSource(repository, "main")
            } catch (error: IllegalArgumentException) {
                repoLayout.error = error.message
                return@Action
            }
            try {
                val source = parseSource(repository, branch.text.toString())
                dialog.dismiss()
                check(source)
            } catch (error: IllegalArgumentException) {
                branchLayout.error = error.message
            }
        })
    }

    /** Loads the repository's branches from GitHub and fills [branch] with the one the user picks. */
    private fun pickBranch(repo: TextInputEditText, branch: TextInputEditText, repoLayout: TextInputLayout, layout: TextInputLayout) {
        val target = try { parseSource(repo.text.toString(), "main") } catch (e: Exception) { repoLayout.error = e.message; return }
        layout.error = null
        layout.helperText = "Loading branches…"
        activity.lifecycleScope.launch {
            val names = runCatching { withContext(Dispatchers.IO) { downloader.branches(target.owner, target.repository) } }
            layout.helperText = null
            if (activity.isFinishing) return@launch
            names.onFailure { layout.error = it.message ?: "Could not load branches" }.onSuccess { list ->
                if (list.isEmpty()) { layout.error = "No branches found"; return@onSuccess }
                val current = list.indexOf(branch.text.toString().trim())
                MaterialAlertDialogBuilder(uiContext).setTitle("Branches of ${target.owner}/${target.repository}")
                    .setSingleChoiceItems(list.toTypedArray(), current) { dialog, which -> branch.setText(list[which]); dialog.dismiss() }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    /**
     * Checks [source] behind a cancellable progress dialog, then shows the review (see [reviewCommit]).
     * Cancel stops waiting at once; a download still finishing in the background is deleted when it returns.
     */
    private fun check(source: GitHubSource, installUnlessWarned: Boolean = false) {
        var job: kotlinx.coroutines.Job? = null
        var finished = false
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val indicator = com.google.android.material.progressindicator.LinearProgressIndicator(uiContext).apply { isIndeterminate = true }
        val frame = android.widget.FrameLayout(uiContext).apply { setPadding(padding, 0, padding, padding / 2); addView(indicator) }
        // Cancel, Back or tapping outside all stop waiting; dismissing after the check finishes does not.
        val progress = showUpdateDialog("Checking for updates…", source.display, primary = null, content = frame,
            onDismissed = { if (!finished) job?.cancel() })
        fun close() { finished = true; progress.dismiss() }
        job = activity.lifecycleScope.launch {
            try {
                val latest = withContext(Dispatchers.IO) { downloader.latestCommit(source) }
                // Nothing to read when the branch still points at the installed package, or at
                // a commit a full check already found identical to it.
                val installed = updater.installed()
                if (installed != null && installed.source == source && updater.currentVersion() == installed.version &&
                    (latest == installed.commit || latest == availability.knownUnchanged(record.id, source))) {
                    indicators.clear(record.id)
                    close()
                    showUpToDate(installed.version, source) {}
                    return@launch
                }
                val cachedDetails = if (installed != null) {
                    indicators.available(record)
                        ?.takeIf { it.source == source && it.commit == latest }
                        ?.let { indicators.details(record.id, it, installed.commit) }
                } else null
                if (cachedDetails != null) {
                    withContext(Dispatchers.IO) { downloader.checkHost(cachedDetails.pkg, hostCompatibilityLevel) }
                    val update = (prepare(source, latest, cachedDetails.pkg, known = cachedDetails) as? Offer.Ready)?.update
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    close()
                    if (update != null) review(update, installUnlessWarned) else showUpToDate(cachedDetails.pkg.version, source) {}
                } else {
                    reviewCommit(source, latest, installUnlessWarned) { kotlinx.coroutines.currentCoroutineContext().ensureActive(); close() }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                close(); throw e
            } catch (e: Exception) { close(); checkFailed(source, e) }
        }
    }

    /** Prepares the update to [commit] of [source] and shows its review. [beforeShowing] runs just before a dialog follows. */
    internal suspend fun reviewCommit(source: GitHubSource, commit: String, installUnlessWarned: Boolean = false, beforeShowing: suspend () -> Unit = {}) {
        val pkg = withContext(Dispatchers.IO) { downloader.manifest(source, commit, hostCompatibilityLevel) }
        val update = (prepare(source, commit, pkg) as? Offer.Ready)?.update
        try { beforeShowing() } catch (e: Throwable) { update?.staged?.deleteRecursively(); throw e }
        if (update != null) review(update, installUnlessWarned) else showUpToDate(pkg.version, source) {}
    }

    private fun review(update: Pending, installUnlessWarned: Boolean) =
        if (installUnlessWarned && warnings(update).isEmpty()) applyUpdate(update) else showReview(update)

    /** What came of preparing an update for the user to decide on. */
    internal sealed interface Offer {
        /** The receiver owns [update] and deletes its staged files unless it is installed. */
        class Ready(val update: Pending) : Offer
        /** There is nothing to install any more. */
        data object None : Offer
        /** Only a downloaded package can describe this update, and no download was allowed. */
        data object NeedsDownload : Offer
    }

    /**
     * Prepares the update a check found, from what that check stored when it still applies and from
     * GitHub otherwise. Clears the app's indicator when there is nothing to install.
     */
    internal suspend fun prepareAvailable(available: VersionUpdateChecker.PublishedVersion, allowDownload: Boolean = true): Offer {
        val details = indicators.details(record.id, available, updater.installed()?.commit)
        val pkg = details?.pkg?.also { downloader.checkHost(it, hostCompatibilityLevel) }
            ?: withContext(Dispatchers.IO) { downloader.manifest(available.source, available.commit, hostCompatibilityLevel) }
        if (!applies(updater, available.source, pkg, available.commit)) { indicators.clear(record.id); return Offer.None }
        return prepare(available.source, available.commit, pkg, details, allowDownload, fromCheck = true)
    }

    /**
     * A linked app is prepared from the new manifest and GitHub's comparison of the installed and new
     * commits (in [known] when already read), without downloading the package. When the comparison
     * cannot describe the update (another repository, an older or diverged commit, a failed or
     * truncated comparison), GitHub's file tree does. Only a first link, or a failed tree, downloads
     * the package to compare it file by file, if [allowDownload].
     */
    private suspend fun prepare(source: GitHubSource, commit: String, pkg: UpdatePackage, known: UpdateDetails? = null,
                                allowDownload: Boolean = true, fromCheck: Boolean = false): Offer {
        val installed = updater.installed()
        val sameRepository = installed != null && installed.source.owner == source.owner && installed.source.repository == source.repository
        val comparison = if (known != null) known.comparison else if (sameRepository) runCatching { withContext(Dispatchers.IO) { downloader.compare(source, installed.commit, commit) } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() else null
        val note = if (installed == null) null else UpdateReviewCopy.historyNote(comparison, otherRepository = !sameRepository)
        suspend fun planned(plan: () -> UpdatePlan?) = withContext(Dispatchers.IO) {
            synchronized(WorkspaceLocks.forWorkspace(record.workspaceDir)) { plan()?.let { it to updater.reviewedFiles(pkg) } }
        }
        val planned = comparison?.let { planned { updater.plan(pkg, it, source) } } ?: if (installed == null) null else {
            val tree = known?.tree ?: runCatching { withContext(Dispatchers.IO) { downloader.tree(source, commit, pkg) } }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
            tree?.let { planned { updater.plan(pkg, it, source) } }
        }
        if (planned != null) {
            val (plan, reviewed) = planned
            if (plan.unchanged) { recordUnchanged(source, commit); return Offer.None }
            return Offer.Ready(Pending(pkg, commit, source, plan.preview, reviewed, staged = null, reusable = plan.reusable, comparison = comparison, note = note, fromCheck = fromCheck))
        }
        if (!allowDownload) return Offer.NeedsDownload
        var download: GitHubUpdateDownloader.Download? = null
        try {
            withContext(Dispatchers.IO) { downloader.download(source, hostCompatibilityLevel, commit).also { download = it } }
            return prepareDownload(download!!, source, comparison, note, fromCheck)
        } catch (e: Throwable) { download?.directory?.deleteRecursively(); throw e }
    }

    /** Compares an already downloaded package with the workspace file by file; deletes it when nothing changed. */
    private suspend fun prepareDownload(value: GitHubUpdateDownloader.Download, source: GitHubSource, comparison: Comparison? = null, note: String? = null, fromCheck: Boolean = false): Offer {
        val (preview, reviewed, unchanged) = withContext(Dispatchers.IO) {
            synchronized(WorkspaceLocks.forWorkspace(record.workspaceDir)) {
                Triple(updater.preview(value.pkg, value.directory, acceptMismatch = true, source = source), updater.reviewedFiles(value.pkg), updater.publisherUnchanged(value.pkg, value.directory, source))
            }
        }
        if (unchanged) {
            recordUnchanged(source, value.commit)
            value.directory.deleteRecursively()
            return Offer.None
        }
        return Offer.Ready(Pending(value.pkg, value.commit, source, preview, reviewed, staged = value.directory, comparison = comparison, note = note, fromCheck = fromCheck))
    }

    private fun recordUnchanged(source: GitHubSource, commit: String) {
        availability.recordUnchanged(record.id, source, commit)
        indicators.clear(record.id)
    }

    private val indicators get() = SubappUpdateIndicators.of(activity)
    private val availability get() = UpdateAvailability.of(activity)

    /** The source Stable/Dev picked in the status sheet, while its check and review are open. */
    private var switchingTo: GitHubSource? = null

    /** The publisher's own repository, from the app's manifest; null when it names none. */
    private fun publisherSource(): GitHubSource? =
        runCatching { UpdatePackage.parse(File(record.workspaceDir, "manifest.json").readText()).source }.getOrNull()

    private fun sameRepository(a: GitHubSource, b: GitHubSource) =
        a.owner.equals(b.owner, ignoreCase = true) && a.repository.equals(b.repository, ignoreCase = true)

    /** Stable or Dev when [source] is the main or dev branch of the publisher's repository; null for any other source. */
    internal fun channelOf(source: GitHubSource): String? {
        val publisher = publisherSource()
        if (publisher != null && !sameRepository(publisher, source)) return null
        return when (source.branch) { STABLE_BRANCH -> "Stable"; DEV_BRANCH -> "Dev"; else -> null }
    }

    /**
     * The status sheet after a check found nothing to install: who the app is, that it is current,
     * and where its updates come from, with Stable/Dev for the publisher's own branches.
     */
    private fun showUpToDate(version: String, source: GitHubSource, onDismissed: () -> Unit) {
        if (activity.isFinishing) { finishFlow(); return }
        switchingTo = null
        val view = android.view.LayoutInflater.from(uiContext).inflate(com.wynh.appapp.R.layout.sheet_update_status, null)
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(uiContext, com.wynh.appapp.R.style.ThemeOverlay_AppApp_BottomSheetDialog).apply {
            setContentView(view)
            behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
        }
        fun <T : android.view.View> find(id: Int): T = view.findViewById(id)
        val metadata = runCatching { com.wynh.appapp.workspace.SubappMetadataLoader.load(record.workspaceDir) }.getOrNull()
        SubappUpdateUi.icon(find(com.wynh.appapp.R.id.update_status_icon), metadata?.icon)
        find<android.widget.TextView>(com.wynh.appapp.R.id.update_status_name).text = metadata?.name?.takeIf { it.isNotBlank() } ?: "App"
        find<android.widget.TextView>(com.wynh.appapp.R.id.update_status_state).setText(com.wynh.appapp.R.string.update_status_up_to_date)
        // Each part stays on one line; only the gap between them may break.
        fun unbroken(text: String) = text.replace(' ', '\u00A0').replace("-", "\u2011")
        find<android.widget.TextView>(com.wynh.appapp.R.id.update_status_meta).text = uiContext.getString(com.wynh.appapp.R.string.update_status_meta,
            unbroken(version), unbroken(uiContext.getString(com.wynh.appapp.R.string.update_status_just_now)))

        val channel = channelOf(source)
        val group = find<com.google.android.material.button.MaterialButtonToggleGroup>(com.wynh.appapp.R.id.update_status_channel)
        val note = find<android.widget.TextView>(com.wynh.appapp.R.id.update_status_channel_note)
        val other = find<android.view.View>(com.wynh.appapp.R.id.update_status_other)
        val back = find<android.widget.Button>(com.wynh.appapp.R.id.update_status_back_to_stable)
        fun describe(dev: Boolean) = note.setText(if (dev) com.wynh.appapp.R.string.update_status_dev_note else com.wynh.appapp.R.string.update_status_stable_note)
        fun switchTo(target: GitHubSource) { switchingTo = target; sheet.dismiss(); check(target) }
        if (channel != null) {
            val devId = com.wynh.appapp.R.id.update_status_dev
            group.check(if (channel == "Dev") devId else com.wynh.appapp.R.id.update_status_stable)
            describe(channel == "Dev")
            group.addOnButtonCheckedListener { _, id, checked ->
                if (!checked) return@addOnButtonCheckedListener
                val dev = id == devId
                describe(dev)
                val target = source.copy(branch = if (dev) DEV_BRANCH else STABLE_BRANCH)
                if (target != source) switchTo(target)
            }
        } else {
            group.visibility = android.view.View.GONE
            other.visibility = android.view.View.VISIBLE
            note.visibility = android.view.View.GONE
            find<android.widget.TextView>(com.wynh.appapp.R.id.update_status_other_repo).text = "${source.owner}/${source.repository}"
            find<android.widget.TextView>(com.wynh.appapp.R.id.update_status_other_branch).text =
                if (source.branch.matches(Regex("[a-f0-9]{40}"))) uiContext.getString(com.wynh.appapp.R.string.update_status_pinned, source.branch.take(7))
                else uiContext.getString(com.wynh.appapp.R.string.update_status_branch, source.branch)
            find<android.view.View>(com.wynh.appapp.R.id.update_status_other_change).setOnClickListener { sheet.dismiss(); changeSource(source) }
            publisherSource()?.let { publisher ->
                back.visibility = android.view.View.VISIBLE
                back.setOnClickListener { switchTo(publisher.copy(branch = STABLE_BRANCH)) }
            }
        }
        find<android.view.View>(com.wynh.appapp.R.id.update_status_other_source).apply {
            visibility = if (channel != null) android.view.View.VISIBLE else android.view.View.GONE
            setOnClickListener { sheet.dismiss(); changeSource(source) }
        }
        val settings = AppSettingsManager(activity)
        find<com.google.android.material.materialswitch.MaterialSwitch>(com.wynh.appapp.R.id.update_status_auto_check).apply {
            isChecked = settings.autoCheckUpdates
            setOnCheckedChangeListener { _, on -> settings.autoCheckUpdates = on }
        }
        find<android.view.View>(com.wynh.appapp.R.id.update_status_auto_label).setOnClickListener {
            find<com.google.android.material.materialswitch.MaterialSwitch>(com.wynh.appapp.R.id.update_status_auto_check).toggle()
        }
        find<android.view.View>(com.wynh.appapp.R.id.update_status_refresh).setOnClickListener { sheet.dismiss(); check(source) }
        find<android.view.View>(com.wynh.appapp.R.id.update_status_done).setOnClickListener { sheet.dismiss() }
        activeDialogs++
        sheet.setOnDismissListener {
            onDismissed()
            activeDialogs = maxOf(0, activeDialogs - 1)
            finishFlow()
        }
        sheet.show()
    }

    private fun checkFailed(source: GitHubSource, e: Exception) {
        if (activity.isFinishing) { finishFlow(); return }
        if (e is IncompatibleHostException) {
            showUpdateDialog("Update App² first", UpdateReviewCopy.checkFailure(e, source),
                primary = Action(uiContext.getString(com.wynh.appapp.R.string.subapp_update_check_host)) {
                    it.dismiss()
                    checkHostUpdates()
                },
                secondary = Action("Change source") { it.dismiss(); changeSource(source) },
                dismissLabel = "Close")
            return
        }
        showUpdateDialog("Couldn't check for updates", UpdateReviewCopy.checkFailure(e, source),
            primary = Action("Try again") { it.dismiss(); check(source) },
            secondary = Action("Change source") { it.dismiss(); changeSource(source) },
            dismissLabel = "Close")
    }

    private fun checkHostUpdates() {
        val indicator = com.google.android.material.progressindicator.LinearProgressIndicator(uiContext).apply { isIndeterminate = true }
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val frame = android.widget.FrameLayout(uiContext).apply { setPadding(padding, 0, padding, padding / 2); addView(indicator) }
        var finished = false
        var job: kotlinx.coroutines.Job? = null
        val progress = showUpdateDialog("Checking App² updates…", "github.com/javiercmh/appapp", primary = null, content = frame,
            onDismissed = { if (!finished) job?.cancel() })
        fun close() { finished = true; progress.dismiss() }
        val devBuild = BuildConfig.BUILD_TYPE == "dev"
        val checker = VersionUpdateChecker()
        job = activity.lifecycleScope.launch {
            try {
                val release = withContext(Dispatchers.IO) { checker.hostRelease(devBuild) }
                val availableRelease = release?.takeIf { it.isNewer(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), devBuild) }
                val settings = AppSettingsManager(activity)
                settings.setCachedHostUpdate(availableRelease)
                close()
                if (availableRelease != null) {
                    HostUpdateSheet(activity, availableRelease, checker, uiContext = uiContext).show()
                } else {
                    android.widget.Toast.makeText(uiContext, com.wynh.appapp.R.string.subapp_update_host_up_to_date, android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                close(); throw e
            } catch (_: Exception) {
                close()
                android.widget.Toast.makeText(uiContext, com.wynh.appapp.R.string.subapp_update_host_failed, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Everything a review shows and an accepted update needs. [staged] is null until the files are
     * downloaded. [fromCheck] means an update check offered it, so it must still be newer when installed.
     */
    internal class Pending(
        val pkg: UpdatePackage, val commit: String, val source: GitHubSource, val preview: UpdatePreview,
        val reviewed: Map<String, String?>, val staged: File?, val reusable: Map<String, String> = emptyMap(),
        val comparison: Comparison? = null, val note: String? = null, val fromCheck: Boolean = false,
    )

    /** Reviews an already downloaded package; its directory is deleted unless the update is applied. */
    internal suspend fun review(value: GitHubUpdateDownloader.Download, source: GitHubSource) {
        val offer = prepareDownload(value, source)
        if (offer is Offer.Ready) showReview(offer.update) else showUpToDate(value.pkg.version, source) {}
    }

    private fun isOlder(update: Pending) = !update.preview.adoption &&
        (UpdateReviewCopy.isOlder(updater.currentVersion(), update.pkg.version) || update.comparison?.status == "behind")

    private fun editedWarning(preview: UpdatePreview): String? = when (preview.edited.size) {
        0 -> null
        1 -> "⚠ 1 code file you edited or removed will be replaced by the publisher's version."
        else -> "⚠ ${preview.edited.size} code files you edited or removed will be replaced by the publisher's versions."
    }

    internal fun granted() = com.wynh.appapp.grants.SubappGrants.store(activity).granted(record.id)

    /** What the user must see before installing [update]; an update with any of these is never installed unseen. */
    /**
     * "Stable" or "Dev" when [update] is the switch the user just picked to the publisher's own main or
     * dev branch, from another branch of the same repository: an expected change, not a source warning.
     */
    internal fun channelSwitch(update: Pending): String? {
        val target = switchingTo?.takeIf { it == update.source } ?: return null
        val old = updater.installed() ?: return null
        if (old.appId != update.pkg.appId || !sameRepository(old.source, target)) return null
        return channelOf(target)
    }

    private fun channelNote(channel: String) =
        if (channel == "Dev") "Switches to Dev: new features first. They may have rough edges."
        else "Switches to Stable: tested releases. The version may be older than the one you have."

    /**
     * Shown, not required: a pending App² update often brings what a subapp's new version uses.
     * A hard requirement is the package's minimum host level, which [prepare] enforces.
     */
    internal fun hostAdvice(): String? = HostUpdateController.pending(activity)?.let { HostUpdateController.adviceFor(activity, it) }

    internal fun warnings(update: Pending): List<String> = listOfNotNull(
        channelSwitch(update)?.let(::channelNote)
            ?: updater.identityMismatch(update.pkg, update.source)?.let { UpdateReviewCopy.identityWarning(it, granted()) },
        if (isOlder(update) && channelSwitch(update) == null) UpdateReviewCopy.versionLine(updater.currentVersion(), update.pkg.version) else null,
        update.note,
        editedWarning(update.preview),
    )

    internal fun confirmLabel(update: Pending) = when {
        channelSwitch(update) != null -> "Switch to ${channelSwitch(update)}"
        isOlder(update) -> "Install older version"
        updater.identityMismatch(update.pkg, update.source) != null -> "Update anyway"
        update.preview.adoption -> "Link and update"
        else -> "Update"
    }

    private fun showReview(update: Pending) {
        val preview = update.preview
        val channel = channelSwitch(update)
        // A picked Stable/Dev switch is expected, so it is described instead of warned about.
        val mismatch = updater.identityMismatch(update.pkg, update.source).takeIf { channel == null }
        val installedVersion = updater.currentVersion()
        val granted = granted()
        val latest = UpdateReviewCopy.whatsNew(update.pkg, installedVersion, update.comparison)
        // What changes comes first; the safety details follow in smaller, muted text.
        val text = android.text.SpannableStringBuilder().apply {
            fun bold(value: String) { val start = length; append(value); setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, length, 0) }
            hostAdvice()?.let { append(it).append("\n\n") }
            if (mismatch != null) append(UpdateReviewCopy.identityWarning(mismatch, granted)).append("\n\n")
            if (channel != null) append(channelNote(channel)).append("\n\n")
            // App² offers any change to managed files, so say whether the version goes up or stays.
            bold(UpdateReviewCopy.versionLine(installedVersion.takeUnless { preview.adoption }, update.pkg.version))
            // A warning above already names the new source.
            append(if (mismatch == null) "\n${update.source.display}\n" else "\n")
            if (latest.isNotEmpty()) { append("\n"); bold("What's new"); append("\n${latest.joinToString("\n")}\n") }
            update.note?.let { append("\n$it\n") }
            editedWarning(preview)?.let { append("\n$it\n") }
        }.trimEnd()
        // The fine print follows the changed files, so expanding the list opens right below What's new.
        val footer = "A recovery backup will be saved in App² → Backup & Restore → Versions." +
            if (mismatch == null) "\n\n" + UpdateReviewCopy.permissionSummary(granted) else ""
        var accepted = false
        showUpdateDialog("Review app update", text, content = changedFilesView(preview), footer = footer,
            primary = Action(confirmLabel(update)) { dialog ->
                accepted = true
                applyUpdate(update)
                dialog.dismiss()
            },
            // Only an app that already follows a source can switch it from here.
            secondary = if (preview.adoption) null else Action("Change source") { it.dismiss(); changeSource(update.source) },
            showAutoCheck = true,
            onDismissed = {
                if (!accepted) {
                    update.staged?.deleteRecursively()
                    val installed = updater.installed()
                    if (!update.preview.adoption && installed != null && update.source == installed.source &&
                        indicators.available(record)?.commit != update.commit &&
                        update.commit.matches(Regex("[a-f0-9]{40}"))) {
                        val details = update.comparison?.let {
                            UpdateDetails(update.source, installed.commit, update.commit, update.pkg, it)
                        }
                        indicators.record(record.id, VersionUpdateChecker.PublishedVersion(update.source, update.commit, update.pkg.version), details)
                    }
                }
            })
    }

    /**
     * "Show changed files (N)" that expands to the added (+), changed (~) and removed (−) paths, with
     * coloured markers, and scrolls them into view; null when none.
     */
    private fun changedFilesView(preview: UpdatePreview): android.view.View? {
        fun color(id: Int) = androidx.core.content.ContextCompat.getColor(uiContext, id)
        val entries = preview.added.map { Triple("+", it, com.wynh.appapp.R.color.accent_green) } +
            preview.changed.map { Triple("~", it, com.wynh.appapp.R.color.accent_blue) } +
            preview.removed.map { Triple("−", it, com.wynh.appapp.R.color.accent_red) }
        if (entries.isEmpty()) return null
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val list = android.widget.TextView(uiContext).apply {
            text = android.text.SpannableStringBuilder().apply {
                entries.sortedBy { it.second }.forEachIndexed { index, (mark, path, markColor) ->
                    if (index > 0) append("\n")
                    val start = length
                    append(mark)
                    setSpan(android.text.style.ForegroundColorSpan(color(markColor)), start, length, 0)
                    setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, length, 0)
                    append("  ").append(path)
                }
            }
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(color(com.wynh.appapp.R.color.on_surface))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(color(com.wynh.appapp.R.color.surface_variant)); cornerRadius = dp(12).toFloat()
            }
            visibility = android.view.View.GONE
        }
        val label = { open: Boolean -> "${if (open) "Hide" else "Show"} changed files (${entries.size})" }
        val toggle = android.widget.TextView(uiContext).apply {
            text = label(false)
            textSize = 14f
            minHeight = dp(48)
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            isClickable = true; isFocusable = true
            val ripple = android.util.TypedValue().also { uiContext.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }
            setBackgroundResource(ripple.resourceId)
            setTextColor(color(com.wynh.appapp.R.color.primary))
            setPadding(dp(20), 0, dp(20), 0)
        }
        val container = LinearLayout(uiContext).apply {
            orientation = LinearLayout.VERTICAL
            addView(toggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(20), 0, dp(20), dp(4)) })
        }
        toggle.setOnClickListener {
            val open = list.visibility != android.view.View.VISIBLE
            list.visibility = if (open) android.view.View.VISIBLE else android.view.View.GONE
            toggle.text = label(open)
            // Bring the opened list into view: as much of it as fits, starting at the toggle.
            if (open) list.post {
                var parent = container.parent
                while (parent != null && parent !is androidx.core.widget.NestedScrollView) parent = parent.parent
                val scroll = parent ?: return@post
                val rect = android.graphics.Rect().also { container.getDrawingRect(it) }
                scroll.offsetDescendantRectToMyCoords(container, rect)
                val bottomAligned = rect.bottom - scroll.height
                scroll.smoothScrollTo(0, minOf(rect.top, maxOf(scroll.scrollY, bottomAligned)))
            }
        }
        return container
    }

    internal class Action(val label: String, val run: (android.app.Dialog) -> Unit)

    /**
     * Every step of the update flow uses this layout so the buttons read the same way: a filled main
     * action ([primary] null hides it), an optional tonal alternative and a text dismiss ([dismissLabel] null hides it). The
     * message scrolls independently and the full-width buttons stay visible at narrow widths and
     * large text sizes, where the platform dialog button bar can clip its last button.
     */
    internal fun showUpdateDialog(title: String, message: CharSequence, primary: Action?, secondary: Action? = null,
                                 dismissLabel: String? = uiContext.getString(android.R.string.cancel),
                                 content: android.view.View? = null, footer: CharSequence? = null,
                                 showAutoCheck: Boolean = false, onDismissed: () -> Unit = {}): android.app.Dialog {
        val dialog = android.app.Dialog(uiContext, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog)
        dialog.setContentView(com.wynh.appapp.R.layout.dialog_update_review)
        dialog.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.findViewById<android.widget.TextView>(com.wynh.appapp.R.id.update_review_title).text = title
        dialog.findViewById<android.widget.TextView>(com.wynh.appapp.R.id.update_review_message).text = message
        if (content != null) {
            dialog.findViewById<android.widget.FrameLayout>(com.wynh.appapp.R.id.update_review_content).apply { addView(content); visibility = android.view.View.VISIBLE }
            // The content continues the message, so close the gap between them.
            dialog.findViewById<android.widget.TextView>(com.wynh.appapp.R.id.update_review_message).apply {
                setPadding(paddingLeft, paddingTop, paddingRight, (4 * activity.resources.displayMetrics.density).toInt())
            }
        }
        if (footer != null) dialog.findViewById<android.widget.TextView>(com.wynh.appapp.R.id.update_review_footer).apply { text = footer; visibility = android.view.View.VISIBLE }
        if (showAutoCheck) {
            val settings = AppSettingsManager(activity)
            dialog.findViewById<android.view.View>(com.wynh.appapp.R.id.update_review_auto_check_group)?.visibility = android.view.View.VISIBLE
            dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(com.wynh.appapp.R.id.update_review_auto_check)?.apply {
                isChecked = settings.autoCheckUpdates
                setOnCheckedChangeListener { _, checked -> settings.autoCheckUpdates = checked }
            }
        }
        dialog.findViewById<android.widget.Button>(com.wynh.appapp.R.id.update_review_confirm).apply {
            if (primary == null) visibility = android.view.View.GONE
            else { text = primary.label; setOnClickListener { primary.run(dialog) } }
        }
        dialog.findViewById<android.widget.Button>(com.wynh.appapp.R.id.update_review_secondary).apply {
            if (secondary != null) { text = secondary.label; visibility = android.view.View.VISIBLE; setOnClickListener { secondary.run(dialog) } }
        }
        dialog.findViewById<android.widget.Button>(com.wynh.appapp.R.id.update_review_cancel).apply {
            if (dismissLabel == null) visibility = android.view.View.GONE
            else { text = dismissLabel; setOnClickListener { dialog.dismiss() } }
        }
        activeDialogs++
        dialog.setOnDismissListener {
            onDismissed()
            activeDialogs = maxOf(0, activeDialogs - 1)
            finishFlow()
        }
        dialog.show()
        return dialog
    }

    /**
     * Installs [update] as a workspace operation, which survives rotation, behind a progress dialog.
     * Library updates run in [SubappUpdateQueue] instead.
     */
    private fun applyUpdate(update: Pending) {
        val install = installation(update)
        val controller = androidx.lifecycle.ViewModelProvider(activity)[com.wynh.appapp.workspace.WorkspaceActionController::class.java]
        val refusal = install.refusal() ?: if (controller.state.value.busy) BUSY else null
        if (refusal != null) { install.cleanup(); error(IllegalStateException(refusal)); return }
        install.start(controller)
    }

    /**
     * An accepted update, independent of the screen that offered it. [refusal] says why it cannot
     * start now; [start] runs it and deletes the staged download afterwards, whatever happens.
     */
    internal class Installation(
        val record: SubappRecord, val name: String, val version: String,
        val refusal: () -> String?, val cleanup: () -> Unit,
        val start: (com.wynh.appapp.workspace.WorkspaceActionController) -> Unit,
    )

    /**
     * An update planned from a comparison downloads the reviewed commit first, while the app keeps
     * running, with a progress count; files the publisher did not change are copied from the
     * workspace when they still match.
     */
    internal fun installation(update: Pending): Installation {
        val name = runCatching { com.google.gson.JsonParser.parseString(File(record.workspaceDir, "manifest.json").readText()).asJsonObject.get("name").asString }
            .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val labels = UpdateReviewCopy.updateLabels(name, update.pkg.version)
        val acceptMismatch = updater.identityMismatch(update.pkg, update.source) != null
        // The operation may outlive this screen, so capture plain values rather than the controller.
        val downloader = downloader
        val updater = updater
        val record = record
        val ai = ai
        val indicators = SubappUpdateIndicators.of(activity.applicationContext)
        val preloads = UpdatePreloads.of(activity.applicationContext)
        val level = hostCompatibilityLevel
        val applies = { applies(WorkspaceUpdater(record.directory), update.source, update.pkg, update.commit) }
        val downloaded = java.util.concurrent.atomic.AtomicReference<File?>(update.staged)
        val cleanup: () -> Unit = { downloaded.get()?.deleteRecursively() }
        return Installation(record, name ?: "App", update.pkg.version, cleanup = cleanup, refusal = {
            when {
                ai.hasRequest(record.id) -> "Finish and save or cancel the AI request before updating."
                com.wynh.appapp.workspace.WorkspaceOperations.isBusy(record.workspaceDir) -> BUSY
                !record.workspaceDir.isDirectory -> "The app was deleted."
                else -> null
            }
        }, start = { controller ->
            val prepare: (() -> Unit)? = if (update.staged != null) null else {
                {
                    val preloaded = preloads.find(record.id, update.commit)
                    val result = downloader.download(update.source, level, update.commit,
                        knownManifest = preloaded?.let { File(it, "manifest.json").readBytes() },
                        reuse = { path, target ->
                            if (preloaded != null) { File(preloaded, path).copyTo(target, overwrite = true); true }
                            else update.reusable[path]?.let { updater.copyIfUnchanged(path, it, target) } ?: false
                        },
                        progress = { done, total -> controller.report(UpdateReviewCopy.downloadProgress, done.toFloat() / total) })
                    downloaded.set(result.directory)
                    // The package must still be the one reviewed; install() checks the staged manifest again.
                    check(result.pkg == update.pkg) { "The update changed since review; check again" }
                    // The library stays usable during the download, so the app may be gone by now.
                    check(record.workspaceDir.isDirectory) { "The app was deleted." }
                    controller.report(UpdateReviewCopy.installProgress)
                }
            }
            // The screen that shows the result is whichever one is started when it finishes.
            controller.execute(record, labels.progress, completion = com.wynh.appapp.workspace.WorkspaceActionController.Completion(com.wynh.appapp.workspace.WorkspaceActionController.Kind.UPDATED, subject = record.id),
                cleanup = cleanup, prepare = prepare) { workspace, history ->
                val files = checkNotNull(downloaded.get()) { "Update files were not downloaded" }
                if (update.fromCheck) check(applies()) { "This update no longer matches the installed app" }
                history.ensureInitialVersion(workspace)
                check(history.saveSnapshot(workspace, labels.before) != null) { "Could not save version history; update cancelled" }
                updater.install(update.pkg, files, update.commit, level, update.reviewed, acceptMismatch = acceptMismatch, source = update.source)
                indicators.clear(record.id)
                preloads.clear(record.id)
                check(history.saveSnapshot(workspace, labels.after) != null) { "App updated, but version history could not be saved" }
            }
        })
    }

    // ---- Bridged updates (SubappUpdateApi): the same check, review data and install, without any screen. ----

    /** Checks the linked source now, like [check]; throws [UpdateApiException] with a code the page shows. */
    internal suspend fun prepareLatest(): Offer {
        val installed = updater.installed() ?: throw UpdateApiException("not_linked", "This app is not linked to an update source.")
        val source = installed.source
        try {
            val latest = withContext(Dispatchers.IO) { downloader.latestCommit(source) }
            if (installed.source == source && updater.currentVersion() == installed.version &&
                (latest == installed.commit || latest == availability.knownUnchanged(record.id, source))) {
                indicators.clear(record.id)
                return Offer.None
            }
            val cached = indicators.available(record)?.takeIf { it.source == source && it.commit == latest }
                ?.let { indicators.details(record.id, it, installed.commit) }
            if (cached != null) {
                withContext(Dispatchers.IO) { downloader.checkHost(cached.pkg, hostCompatibilityLevel) }
                return prepare(source, latest, cached.pkg, known = cached)
            }
            val pkg = withContext(Dispatchers.IO) { downloader.manifest(source, latest, hostCompatibilityLevel) }
            return prepare(source, latest, pkg)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: UpdateApiException) {
            throw e
        } catch (e: IncompatibleHostException) {
            throw UpdateApiException("needs_host", e.message.orEmpty())
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            throw UpdateApiException(when {
                "(422)" in message || "No commit found" in message || "Branch not found" in message -> "branch_not_found"
                "(404)" in message -> "repository_not_found"
                "(403)" in message || "(429)" in message -> "rate_limited"
                e is java.net.UnknownHostException || e is java.net.SocketTimeoutException || e is java.net.ConnectException -> "offline"
                else -> "failed"
            }, message)
        }
    }

    /** What the page needs to draw the review of [update]: data only, so it words everything itself. */
    internal fun reviewJson(update: Pending): com.google.gson.JsonObject {
        fun strings(values: Collection<String>) = com.google.gson.JsonArray().also { array -> values.forEach(array::add) }
        val installedVersion = updater.currentVersion()
        val old = updater.installed()
        val comparison = update.comparison
        return com.google.gson.JsonObject().apply {
            addProperty("version", update.pkg.version)
            if (installedVersion != null && !update.preview.adoption) addProperty("installedVersion", installedVersion)
            addProperty("direction", when {
                installedVersion == null || update.preview.adoption -> "new"
                else -> when (UpdateReviewCopy.compareVersions(update.pkg.version, installedVersion)) {
                    null -> if (installedVersion == update.pkg.version) "same" else "unknown"
                    0 -> "same"
                    in 1..Int.MAX_VALUE -> "newer"
                    else -> "older"
                }
            })
            addProperty("goesBack", isOlder(update))
            add("source", com.google.gson.JsonObject().apply {
                addProperty("owner", update.source.owner)
                addProperty("repository", update.source.repository)
                addProperty("branch", update.source.branch)
                channelOf(update.source)?.let { addProperty("channel", it.lowercase()) }
            })
            // The publisher's release notes from the installed version up to this one, newest first.
            val notes = update.pkg.whatsNew.filterKeys { version ->
                val above = installedVersion == null || (UpdateReviewCopy.compareVersions(version, installedVersion) ?: 1) > 0
                val within = (UpdateReviewCopy.compareVersions(version, update.pkg.version) ?: 0) <= 0
                above && within
            }.toList().sortedWith { a, b -> UpdateReviewCopy.compareVersions(b.first, a.first) ?: 0 }
            add("releaseNotes", com.google.gson.JsonArray().also { array ->
                notes.forEach { (version, lines) -> array.add(com.google.gson.JsonObject().apply { addProperty("version", version); add("lines", strings(lines)) }) }
            })
            if (comparison != null) add("commits", com.google.gson.JsonObject().apply {
                addProperty("status", comparison.status)
                add("subjects", strings(comparison.subjects.take(20)))
                addProperty("total", comparison.totalCommits)
                addProperty("behindBy", comparison.behindBy)
            })
            if (old != null && old.source.owner == update.source.owner && old.source.repository == update.source.repository) Unit
            else if (old != null) addProperty("otherRepository", true)
            if (old != null && (old.appId != update.pkg.appId || old.source != update.source)) add("identityChange", com.google.gson.JsonObject().apply {
                if (old.appId != update.pkg.appId) { addProperty("publisherFrom", old.appId); addProperty("publisherTo", update.pkg.appId) }
                if (old.source != update.source) { addProperty("sourceFrom", old.source.display); addProperty("sourceTo", update.source.display) }
            })
            add("files", com.google.gson.JsonObject().apply {
                add("added", strings(update.preview.added))
                add("changed", strings(update.preview.changed))
                add("removed", strings(update.preview.removed))
            })
            add("editedFiles", strings(update.preview.edited))
            add("permissions", strings(granted().map { it.key }))
            addProperty("autoCheck", AppSettingsManager(activity).autoCheckUpdates)
        }
    }

    /**
     * Installs [update] like [installation] does, but reports [progress] to the page instead of a host
     * dialog. The page reloads when the files are replaced; the returned outcome is also what it reads after.
     */
    internal suspend fun installNow(update: Pending, progress: (String, Float?) -> Unit): com.google.gson.JsonObject {
        val labels = UpdateReviewCopy.updateLabels(
            runCatching { com.google.gson.JsonParser.parseString(File(record.workspaceDir, "manifest.json").readText()).asJsonObject.get("name").asString }.getOrNull(),
            update.pkg.version)
        val acceptMismatch = updater.identityMismatch(update.pkg, update.source) != null
        var files: File? = update.staged
        try {
            if (ai.hasRequest(record.id)) throw UpdateApiException("ai_active", "Finish and save or cancel the AI request before updating.")
            if (com.wynh.appapp.workspace.WorkspaceOperations.isBusy(record.workspaceDir)) throw UpdateApiException("busy", BUSY)
            if (files == null) {
                progress("download", 0f)
                val preloaded = UpdatePreloads.of(activity.applicationContext).find(record.id, update.commit)
                val result = withContext(Dispatchers.IO) {
                    downloader.download(update.source, hostCompatibilityLevel, update.commit,
                        knownManifest = preloaded?.let { File(it, "manifest.json").readBytes() },
                        reuse = { path, target ->
                            if (preloaded != null) { File(preloaded, path).copyTo(target, overwrite = true); true }
                            else update.reusable[path]?.let { updater.copyIfUnchanged(path, it, target) } ?: false
                        },
                        progress = { done, total -> progress("download", done.toFloat() / total) })
                }
                files = result.directory
                if (result.pkg != update.pkg) throw UpdateApiException("changed", "The update changed since review; check again.")
            }
            progress("install", null)
            if (update.fromCheck && !applies(updater, update.source, update.pkg, update.commit)) throw UpdateApiException("changed", "This update no longer matches the installed app.")
            val lease = try { com.wynh.appapp.workspace.WorkspaceOperations.reserve(record.workspaceDir, true) }
                catch (e: Exception) { throw UpdateApiException("busy", e.message ?: BUSY) }
            var paused = false
            try {
                com.wynh.appapp.SubappSessionRegistry.pause(record.id); paused = true
                val staged = files!!
                withContext(Dispatchers.IO) {
                    lease.run {
                        val workspace = com.wynh.appapp.workspace.WorkspaceManager(activity.application, workspaceDir = record.workspaceDir)
                        val history = com.wynh.appapp.workspace.WorkspaceHistoryManager(activity.application, appDirectory = record.directory)
                        history.ensureInitialVersion(workspace)
                        check(history.saveSnapshot(workspace, labels.before) != null) { "Could not save version history; update cancelled" }
                        updater.install(update.pkg, staged, update.commit, hostCompatibilityLevel, update.reviewed, acceptMismatch = acceptMismatch, source = update.source)
                        indicators.clear(record.id)
                        UpdatePreloads.of(activity.applicationContext).clear(record.id)
                        history.saveSnapshot(workspace, labels.after)
                    }
                }
                val outcome = com.google.gson.JsonObject().apply { addProperty("updated", true); addProperty("version", update.pkg.version) }
                BridgedSubappUpdates.recordResult(record.id, outcome)
                return outcome
            } catch (e: UpdateApiException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = UpdateApiException("install_failed", e.message ?: "Update failed.")
                BridgedSubappUpdates.recordFailure(record.id, failure)
                throw failure
            } finally {
                lease.close()
                if (paused) com.wynh.appapp.SubappSessionRegistry.resume(record.id)
            }
        } finally {
            withContext(Dispatchers.IO) { runCatching { files?.deleteRecursively() } }
        }
    }

    private companion object {
        const val BUSY = "A workspace operation is already in progress."
        const val STABLE_BRANCH = "main"
        const val DEV_BRANCH = "dev"

        fun applies(updater: WorkspaceUpdater, source: GitHubSource, pkg: UpdatePackage, commit: String): Boolean {
            val installed = updater.installed()
            return installed?.source == source && VersionUpdateChecker.isApplicable(pkg.version, commit, updater.currentVersion(), installed.commit)
        }
    }
}
