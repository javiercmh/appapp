package com.wynh.chimera

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import java.io.File
import kotlin.concurrent.thread

/**
 * The one place to review updates: the app's status, the content and app updates that are ready,
 * and the install's own track (Stable or Dev, fixed by which app this is) with automatic checks.
 */
class ChimeraUpdateSheet(
    private val activity: AppCompatActivity,
    private val updates: ChimeraUpdates,
    private val appName: String,
) {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var dialog: BottomSheetDialog
    private lateinit var view: View
    private val state get() = view.findViewById<TextView>(R.id.updates_state)
    private val meta get() = view.findViewById<TextView>(R.id.updates_meta)
    private val progress get() = view.findViewById<LinearProgressIndicator>(R.id.updates_progress)
    private val rows get() = view.findViewById<LinearLayout>(R.id.updates_rows)
    private val ready get() = view.findViewById<View>(R.id.updates_ready)
    private val settings get() = view.findViewById<View>(R.id.updates_settings)
    private val refresh get() = view.findViewById<View>(R.id.updates_refresh)
    private val install get() = view.findViewById<MaterialButton>(R.id.updates_install)
    private var found: ChimeraUpdates.Found? = null
    private var content: CheckBox? = null
    private var app: CheckBox? = null
    private var busy = false
    private var closed = false
    /** The download of a review waiting for the publisher confirmation; discarded when the user declines or the sheet closes. */
    private var waiting: ChimeraUpdates.StagedContent? = null

    /** The launcher label: "LingoMage" or, for the Dev app, "LingoMage Dev". */
    private val label: String by lazy {
        activity.applicationInfo.loadLabel(activity.packageManager).toString().ifBlank { appName }
    }

    fun show(onClosed: () -> Unit, alreadyFound: ChimeraUpdates.Found? = null) {
        view = LayoutInflater.from(activity).inflate(R.layout.chimera_update_sheet, null)
        dialog = BottomSheetDialog(activity).apply {
            setContentView(view)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
            setOnDismissListener { closed = true; waiting?.discard(); waiting = null; onClosed() }
        }
        bind()
        dialog.show()
        if (alreadyFound != null) render(alreadyFound) else check()
    }

    private fun bind() {
        view.findViewById<ShapeableImageView>(R.id.updates_icon).apply {
            shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setAllCorners(CornerFamily.ROUNDED, resources.displayMetrics.density * 12f).build()
            setImageDrawable(activity.packageManager.getApplicationIcon(activity.applicationInfo))
        }
        view.findViewById<TextView>(R.id.updates_name).text = label
        refresh.setOnClickListener { if (!busy) check() }
        install.setOnClickListener { install() }
        view.findViewById<View>(R.id.updates_later).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.updates_close).setOnClickListener { dialog.dismiss() }

        val dev = updates.devInstall
        view.findViewById<TextView>(R.id.updates_track_title).setText(if (dev) R.string.updates_dev_title else R.string.updates_stable_title)
        view.findViewById<TextView>(R.id.updates_track_note).setText(if (dev) R.string.updates_dev_note else R.string.updates_stable_note)
        otherApp(dev)

        val auto = view.findViewById<MaterialSwitch>(R.id.updates_auto)
        auto.isChecked = updates.autoCheck
        auto.setOnCheckedChangeListener { _, on -> updates.autoCheck = on }
        view.findViewById<View>(R.id.updates_auto_text).setOnClickListener { auto.toggle() }
        paintMeta()
    }

    /** One quiet line naming the other track's app, linked to where it can be downloaded. */
    private fun otherApp(dev: Boolean) {
        val line = view.findViewById<TextView>(R.id.updates_other_app)
        val url = updates.otherAppUrl()
        if (url == null) { line.visibility = View.GONE; return }
        val base = label.removeSuffix(" Dev")
        val other = if (dev) base else "$base Dev"
        val text = activity.getString(if (dev) R.string.updates_other_stable else R.string.updates_other_dev, other)
        val start = text.indexOf(other)
        line.text = SpannableStringBuilder(text).apply {
            if (start >= 0) setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) { open(url) }
            }, start, start + other.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        line.movementMethod = LinkMovementMethod.getInstance()
    }

    private fun open(url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
    }

    /** "Version 1.9.0 · checked 7:49 AM"; each part stays unbroken. */
    private fun paintMeta() {
        val version = (updates.installedVersion() ?: "").replace("-", "‑")
        val last = updates.lastChecked
        meta.text = if (last <= 0) activity.getString(R.string.updates_meta_never, version) else {
            val now = System.currentTimeMillis()
            val time = if (now - last < DateUtils.MINUTE_IN_MILLIS) activity.getString(R.string.updates_just_now)
            else DateUtils.formatSameDayTime(last, now, java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).toString()
            activity.getString(R.string.updates_meta, version, time.replace(' ', ' '))
        }
    }

    private fun stateText(text: CharSequence, color: Int = R.color.on_surface_muted) {
        state.text = text
        state.setTextColor(ContextCompat.getColor(activity, color))
    }

    private fun check() {
        setBusy(true, activity.getString(R.string.updates_checking))
        thread(name = "chimera-update-check") {
            val result = runCatching { updates.check() }.getOrNull()
            main.post { if (!closed) { setBusy(false); if (result == null) renderFailed() else render(result) } }
        }
    }

    private fun setBusy(on: Boolean, message: String? = null, indeterminate: Boolean = true) {
        busy = on
        if (!on) { dialog.setCancelable(true); dialog.setCanceledOnTouchOutside(true) }
        progress.visibility = if (on) View.VISIBLE else View.GONE
        progress.isIndeterminate = indeterminate
        install.isEnabled = !on
        refresh.isEnabled = !on
        refresh.alpha = if (on) 0.38f else 1f
        if (message != null) stateText(message)
    }

    private fun showReady(on: Boolean) {
        ready.visibility = if (on) View.VISIBLE else View.GONE
        settings.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun renderFailed() {
        rows.removeAllViews(); showReady(false); paintMeta()
        stateText(activity.getString(R.string.updates_failed), R.color.error)
    }

    private fun render(result: ChimeraUpdates.Found) {
        found = result
        rows.removeAllViews(); content = null; app = null
        paintMeta()
        if (!result.any) {
            showReady(false)
            if (result.failed) stateText(activity.getString(R.string.updates_failed), R.color.error)
            else stateText(activity.getString(R.string.updates_up_to_date), R.color.accent_green)
            return
        }
        showReady(true)
        result.content?.let { c ->
            val title = if (c.version == updates.installedVersion()) activity.getString(R.string.updates_row_content_latest, appName)
            else activity.getString(R.string.updates_row_content, appName, c.version)
            content = row(title, activity.getString(R.string.updates_row_content_note))
        }
        result.app?.let { a ->
            val mb = ((a.apk?.size ?: 0L) / (1024 * 1024)).coerceAtLeast(1)
            app = row(activity.getString(R.string.updates_row_app, a.version), activity.getString(R.string.updates_row_app_note, mb))
        }
        val count = listOfNotNull(result.content, result.app).size
        stateText(if (count == 1) activity.getString(R.string.updates_ready_one) else activity.getString(R.string.updates_ready_count, count), R.color.primary)
    }

    private fun row(title: String, note: String): CheckBox {
        val density = activity.resources.displayMetrics.density
        val box = CheckBox(activity).apply {
            isChecked = true; text = title; minHeight = (48 * density).toInt()
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            buttonTintList = ContextCompat.getColorStateList(activity, R.color.primary)
        }
        rows.addView(box)
        rows.addView(TextView(activity).apply {
            text = note; setPadding((32 * density).toInt(), 0, 0, (8 * density).toInt())
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            textSize = 13f
        })
        return box
    }

    /** [accepted] is the publisher change the user has just been warned about and agreed to. */
    private fun install(accepted: ChimeraUpdates.PublisherChange? = null, reviewed: ChimeraUpdates.StagedContent? = null) {
        val result = found ?: return
        val wantContent = content?.isChecked == true && result.content != null
        val wantApp = app?.isChecked == true && result.app != null
        if (!wantContent && !wantApp) { dialog.dismiss(); return }
        setBusy(true, activity.getString(R.string.updates_installing))
        // A stray tap or Back must not drop the app half: its installer opens from this sheet.
        dialog.setCancelable(false)
        thread(name = "chimera-update") {
            // A changed publisher is allowed, but only after the user has seen a warning and confirmed.
            // The review's download is kept and installed, so the content is fetched once.
            var staged = reviewed
            if (wantContent && accepted == null) {
                val review = runCatching { updates.reviewContent(result.content!!) }
                review.onFailure { main.post { if (!closed) { setBusy(false); stateText(activity.getString(R.string.updates_install_failed), R.color.error) } } }
                val reviewResult = review.getOrNull() ?: return@thread
                val change = reviewResult.publisherChange
                staged = reviewResult.staged
                if (change != null) {
                    main.post {
                        if (closed) { staged?.discard(); return@post }
                        setBusy(false)
                        waiting = staged
                        confirmPublisher(change, onConfirm = { waiting = null; install(change, staged) }, onDecline = { staged?.discard(); waiting = null })
                    }
                    return@thread
                }
            }
            val problem = runCatching {
                if (wantContent) {
                    main.post { stateText(activity.getString(R.string.updates_installing_content, appName)) }
                    updates.applyContentAndReload(result.content!!, acceptedChange = accepted, staged = staged)
                } else staged?.discard()
                var apk: File? = null
                if (wantApp) {
                    main.post { stateText(activity.getString(R.string.updates_downloading_app)); progress.isIndeterminate = false; progress.max = 100 }
                    val total = (result.app!!.apk?.size ?: 1L).coerceAtLeast(1)
                    apk = updates.downloadApp(result.app) { bytes -> main.post { progress.progress = (bytes * 100 / total).toInt() } }
                }
                apk
            }
            // The check after a content update reaches the network, so it runs here, not on the main thread.
            val after = if (problem.isSuccess && problem.getOrNull() == null) runCatching { updates.check() }.getOrNull() else null
            main.post {
                if (closed) return@post
                problem.onFailure { setBusy(false); stateText(activity.getString(R.string.updates_install_failed), R.color.error); return@post }
                val apk = problem.getOrNull()
                setBusy(false)
                if (apk != null) { launchInstaller(apk); dialog.dismiss() }
                else {
                    if (after != null) render(after) else { showReady(false); paintMeta() }
                    if (after?.any != true) stateText(activity.getString(R.string.updates_done), R.color.accent_green)
                }
            }
        }
    }

    private fun confirmPublisher(change: ChimeraUpdates.PublisherChange, onConfirm: () -> Unit, onDecline: () -> Unit) {
        val lines = buildList {
            if (change.previousAppId != change.appId) add(activity.getString(R.string.updates_publisher_id, change.previousAppId, change.appId))
            if (change.previousSource != change.source) add(activity.getString(R.string.updates_publisher_source, change.previousSource.display, change.source.display))
        }
        var confirmed = false
        AlertDialog.Builder(activity)
            .setTitle(R.string.updates_publisher_title)
            .setMessage(activity.getString(R.string.updates_publisher_message, lines.joinToString("\n")))
            .setPositiveButton(R.string.updates_publisher_install) { _, _ -> confirmed = true; onConfirm() }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (!confirmed) onDecline() }
            .show()
    }

    private fun launchInstaller(apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { activity.startActivity(intent) }
        catch (_: ActivityNotFoundException) { found?.app?.url?.let(::open) }
    }
}
