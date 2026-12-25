package com.wynh.appapp.updates

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.wynh.appapp.R
import com.wynh.appapp.databinding.SheetUpdatesBothBinding
import com.wynh.appapp.host.HostCompatibility
import com.wynh.appapp.workspace.SubappMetadataLoader
import com.wynh.appapp.workspace.SubappRecord

/**
 * A subapp update and an App² update found together. New subapp versions usually rely on the App²
 * released with them, so "Update both" installs App² first and the subapp after App² restarts
 * ([ChainedUpdate]). Updating the subapp alone stays possible but is a muted link with a warning,
 * and it is not offered when the new version requires a higher host level than this App² has.
 */
class UpdateBothSheet(
    private val activity: AppCompatActivity,
    private val record: SubappRecord,
    private val subapp: VersionUpdateChecker.PublishedVersion,
    private val host: VersionUpdateChecker.Release,
    private val checker: VersionUpdateChecker,
    private val uiContext: Context = activity,
    private val reviewSubapp: () -> Unit,
) {
    private val view = SheetUpdatesBothBinding.inflate(android.view.LayoutInflater.from(uiContext))

    fun show(): BottomSheetDialog {
        val sheet = BottomSheetDialog(uiContext, R.style.ThemeOverlay_AppApp_BottomSheetDialog)
        sheet.setContentView(view.root)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true

        val metadata = SubappMetadataLoader.load(record.workspaceDir)
        val name = metadata.name.ifBlank { "App" }
        val locked = requiresNewerHost(activity, record, subapp)
        view.updatesBothOrder.text = uiContext.getString(R.string.updates_both_order, name)
        view.updatesBothHostName.text = HostUpdateController.title(activity, host)
        SubappUpdateUi.icon(view.updatesBothAppIcon, metadata.icon)
        view.updatesBothAppName.text = uiContext.getString(R.string.subapp_update_title, name, subapp.version)
        val installed = WorkspaceUpdater(record.directory).currentVersion().orEmpty()
        view.updatesBothAppVersions.text = if (installed == subapp.version) uiContext.getString(R.string.subapp_update_same_version)
            else uiContext.getString(R.string.subapp_update_installed, installed)
        view.updatesBothAppRow.alpha = if (locked) 0.5f else 1f
        view.updatesBothAppNote.setText(if (locked) R.string.updates_both_app_locked else R.string.updates_both_app_soft)
        view.updatesBothAppOnly.isVisible = !locked
        view.updatesBothAppOnly.text = uiContext.getString(R.string.updates_both_app_only, name)

        view.updatesBothAction.setOnClickListener {
            ChainedUpdate.of(activity).save(listOf(record.id))
            sheet.dismiss()
            HostUpdateSheet(activity, host, checker, uiContext = uiContext, installNow = true).show()
        }
        view.updatesBothHostAction.setOnClickListener {
            sheet.dismiss()
            HostUpdateSheet(activity, host, checker, uiContext = uiContext).show()
        }
        view.updatesBothAppOnly.setOnClickListener { sheet.dismiss(); reviewSubapp() }
        sheet.show()
        return sheet
    }

    companion object {
        /** True when the check read the new package and it asks for a higher host level than this App² supports. */
        internal fun requiresNewerHost(context: Context, record: SubappRecord, subapp: VersionUpdateChecker.PublishedVersion): Boolean {
            val base = runCatching { WorkspaceUpdater(record.directory).installed()?.commit }.getOrNull()
            val pkg = SubappUpdateIndicators.of(context).details(record.id, subapp, base)?.pkg ?: return false
            return pkg.minimumHostVersion > HostCompatibility.LEVEL
        }
    }
}
