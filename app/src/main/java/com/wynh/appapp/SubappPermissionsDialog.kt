package com.wynh.appapp

import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wynh.appapp.ai.AppAiApplication
import com.wynh.appapp.databinding.ItemPermissionBinding
import com.wynh.appapp.grants.SubappCapability
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.workspace.SubappRecord
import kotlinx.coroutines.launch
import java.util.WeakHashMap

/**
 * Shared per-subapp capability permissions dialog (Internet, AI services, Notifications)
 * used by both the App² library menu and `window.AppSettings` inside a running subapp.
 */
object SubappPermissionsDialog {
    private val open = WeakHashMap<ComponentActivity, AlertDialog>()

    fun show(
        activity: ComponentActivity,
        record: SubappRecord,
        name: String,
        notificationsAllowed: Boolean,
        fromRuntime: Boolean = false,
        onNetworkChanged: (() -> Unit)? = null,
        uiContext: android.content.Context = activity,
        onClosed: () -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (open[activity]?.isShowing == true) return

        val appAi = (activity.application as? AppAiApplication)?.ai?.forApp(record.id)
        val aiReady = appAi?.registry?.providers?.any { it.connected() } == true
        val permissions = listOf(
            Triple(
                SubappCapability.NETWORK,
                R.string.library_permission_internet_title,
                if (fromRuntime) R.string.subapp_permissions_network_reload_note else R.string.library_permission_internet_summary
            ),
            Triple(
                SubappCapability.AI,
                R.string.library_permission_ai_title,
                if (aiReady) R.string.library_permission_ai_summary else R.string.library_permission_ai_setup
            ),
            Triple(
                SubappCapability.NOTIFICATIONS,
                R.string.library_permission_notifications_title,
                if (notificationsAllowed) R.string.library_permission_notifications_summary else R.string.library_permission_notifications_setup
            ),
        )
        val granted = SubappGrants.store(activity).granted(record.id)
        val beforeNetwork = SubappCapability.NETWORK in granted
        val content = LayoutInflater.from(uiContext).inflate(R.layout.dialog_list_content, null)
        val rows = content.findViewById<LinearLayout>(R.id.dialog_list)
        var aiSummaryView: TextView? = null
        val switches = permissions.associate { (capability, title, summary) ->
            val row = ItemPermissionBinding.inflate(LayoutInflater.from(uiContext), rows, true)
            row.permissionSwitch.setText(title)
            row.permissionSwitch.isChecked = capability in granted
            row.permissionSummary.setText(summary)
            if (capability == SubappCapability.AI) aiSummaryView = row.permissionSummary
            capability to row.permissionSwitch
        }

        var askReload = false
        val dialog = MaterialAlertDialogBuilder(uiContext)
            .setTitle(uiContext.getString(R.string.library_permissions_title, name))
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.library_permissions_done) { _, _ ->
                switches.forEach { (capability, control) ->
                    SubappGrants.setGranted(activity, record.id, capability, control.isChecked)
                }
                val afterNetwork = switches[SubappCapability.NETWORK]?.isChecked == true
                if (onNetworkChanged != null && beforeNetwork != afterNetwork) {
                    askReload = true
                }
            }
            .create()
        val aiJob = appAi?.let { scope ->
            activity.lifecycleScope.launch {
                scope.connectionChanges.collect {
                    val ready = scope.registry.providers.any { it.connected() }
                    aiSummaryView?.setText(if (ready) R.string.library_permission_ai_summary else R.string.library_permission_ai_setup)
                }
            }
        }
        dialog.setOnDismissListener {
            aiJob?.cancel()
            if (open[activity] === dialog) open.remove(activity)
            if (askReload && onNetworkChanged != null && !activity.isFinishing && !activity.isDestroyed) {
                MaterialAlertDialogBuilder(uiContext)
                    .setTitle(R.string.subapp_permissions_reload_title)
                    .setMessage(R.string.subapp_permissions_reload_message)
                    .setNegativeButton(R.string.subapp_permissions_later) { _, _ ->
                        activity.window.decorView.post(onClosed)
                    }
                    .setPositiveButton(R.string.subapp_permissions_reload_action) { _, _ ->
                        onNetworkChanged()
                    }
                    .setOnCancelListener {
                        activity.window.decorView.post(onClosed)
                    }
                    .show()
            } else {
                activity.window.decorView.post(onClosed)
            }
        }
        open[activity] = dialog
        dialog.show()
    }
}
