package com.wynh.appapp

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.wynh.appapp.bridge.NativeStorageBridge
import com.wynh.appapp.grants.SubappCapability
import com.wynh.appapp.grants.SubappGrants
import com.wynh.appapp.workspace.SubappRecord
import java.util.WeakHashMap

/**
 * Focused notification and exact-alarm settings dialog for a single running subapp.
 */
object SubappNotificationsDialog {
    private val open = WeakHashMap<ComponentActivity, AlertDialog>()

    fun show(
        activity: ComponentActivity,
        record: SubappRecord,
        onRequestNotificationPermission: () -> Unit,
        onPermissionCallbackRegistrar: ((() -> Unit)?) -> Unit,
        uiContext: Context = activity,
        onClosed: () -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (open[activity]?.isShowing == true) return

        val view = LayoutInflater.from(uiContext).inflate(R.layout.dialog_subapp_notifications, null)
        val appSwitch = view.findViewById<MaterialSwitch>(R.id.subapp_notif_app_switch)
        val systemStatus = view.findViewById<TextView>(R.id.subapp_notif_system_status)
        val systemButton = view.findViewById<MaterialButton>(R.id.subapp_notif_system_btn)
        val alarmStatus = view.findViewById<TextView>(R.id.subapp_notif_alarm_status)
        val alarmButton = view.findViewById<MaterialButton>(R.id.subapp_notif_alarm_btn)

        val appName = SubappGrants.displayName(activity, record.id)
        appSwitch.text = uiContext.getString(R.string.subapp_notifications_allow_app, appName)
        appSwitch.isChecked = SubappGrants.isGranted(activity, record.id, SubappCapability.NOTIFICATIONS)
        appSwitch.setOnCheckedChangeListener { _, checked ->
            SubappGrants.setGranted(activity, record.id, SubappCapability.NOTIFICATIONS, checked)
        }

        var promptedOsThisOpen = false
        fun notificationsAllowed(): Boolean {
            val runtimeGranted = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            return runtimeGranted && NotificationManagerCompat.from(activity).areNotificationsEnabled()
        }

        fun openAppNotificationSettings() {
            val screens = listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", activity.packageName, null)
                )
            )
            screens.forEach { intent ->
                try {
                    activity.startActivity(intent)
                    return
                } catch (_: Exception) {
                }
            }
        }

        fun refresh() {
            val allowed = notificationsAllowed()
            val statusLabel = uiContext.getString(
                if (allowed) R.string.settings_notifications_allowed else R.string.settings_notifications_blocked
            )
            systemStatus.text = "${uiContext.getString(R.string.subapp_notifications_system_label)}: $statusLabel"
            systemStatus.setTextColor(
                ContextCompat.getColor(uiContext, if (allowed) R.color.accent_green else R.color.accent_red)
            )
            systemButton.text = uiContext.getString(
                if (!allowed && Build.VERSION.SDK_INT >= 33 && !promptedOsThisOpen) R.string.settings_notifications_allow
                else R.string.settings_notifications_open
            )

            val exact = NativeStorageBridge.canScheduleExact(activity)
            alarmStatus.text = uiContext.getString(
                if (exact) R.string.settings_exact_alarms_allowed else R.string.settings_exact_alarms_blocked
            )
            alarmStatus.setTextColor(
                ContextCompat.getColor(uiContext, if (exact) R.color.accent_green else R.color.accent_red)
            )
            alarmButton.visibility = if (exact) View.GONE else View.VISIBLE
        }

        systemButton.setOnClickListener {
            if (!notificationsAllowed() && Build.VERSION.SDK_INT >= 33 && !promptedOsThisOpen) {
                promptedOsThisOpen = true
                onRequestNotificationPermission()
            } else {
                openAppNotificationSettings()
            }
        }
        alarmButton.setOnClickListener {
            if (Build.VERSION.SDK_INT < 31 || NativeStorageBridge.canScheduleExact(activity)) return@setOnClickListener
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                .setData(Uri.parse("package:${activity.packageName}"))
            if (intent.resolveActivity(activity.packageManager) != null) {
                activity.startActivity(intent)
            } else {
                Toast.makeText(uiContext, R.string.settings_exact_alarms_open_failed, Toast.LENGTH_SHORT).show()
            }
        }

        refresh()
        onPermissionCallbackRegistrar { refresh() }

        val dialog = MaterialAlertDialogBuilder(uiContext)
            .setTitle(R.string.subapp_notifications_title)
            .setView(view)
            .setPositiveButton(R.string.library_permissions_done, null)
            .create()
        dialog.setOnDismissListener {
            onPermissionCallbackRegistrar(null)
            if (open[activity] === dialog) open.remove(activity)
            activity.window.decorView.post(onClosed)
        }
        open[activity] = dialog
        dialog.show()
    }
}
