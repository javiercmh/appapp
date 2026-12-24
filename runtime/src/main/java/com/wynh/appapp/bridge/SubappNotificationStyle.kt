package com.wynh.appapp.bridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.wynh.appapp.host.runtimeHost
import com.wynh.appapp.runtime.R
import com.wynh.appapp.workspace.SubappMetadataLoader
import com.wynh.appapp.workspace.SubappRepository

/**
 * Makes a notification recognisably the subapp's: its one-colour icon in the status bar, and in a
 * library host also its icon and name. A standalone app already shows its own name and launcher icon.
 */
internal object SubappNotificationStyle {
    const val SUMMARY_ID = Int.MIN_VALUE

    fun apply(context: Context, builder: NotificationCompat.Builder, subappId: String, fallbackSmallIcon: Int = R.drawable.runtime_ic_notification) {
        builder.setSmallIcon(fallbackSmallIcon)
        val workspace = runCatching { SubappRepository(context).resolve(subappId)?.workspaceDir }.getOrNull() ?: return
        val metadata = SubappMetadataLoader.load(workspace)
        SubappMetadataLoader.monochromeIcon(workspace)?.let { builder.setSmallIcon(IconCompat.createWithBitmap(it)) }
        metadata.themeColor?.let(builder::setColor)
        if (context.runtimeHost?.fixedAppId != null) return
        metadata.icon?.let(builder::setLargeIcon)
        if (metadata.name.isNotBlank()) builder.setSubText(metadata.name)
    }

    /**
     * Posts a subapp's notification. A library host also gives each subapp its own group, with the
     * summary Android needs to keep it: otherwise it bundles different subapps under the host's name
     * and icon. Ongoing notifications (timer, AI) are left to Android.
     */
    @SuppressLint("MissingPermission")
    fun post(context: Context, subappId: String, id: Int, notification: Notification, open: Intent) {
        val manager = NotificationManagerCompat.from(context)
        if (context.runtimeHost?.fixedAppId != null) return manager.notify(subappId, id, notification)
        val group = group(subappId)
        manager.notify(subappId, id, NotificationCompat.Builder(context, notification).setGroup(group).build())
        val summary = NotificationCompat.Builder(context, NativeStorageBridge.CHANNEL_ID)
            .setGroup(group)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, NativeStorageBridge.scopedId(subappId, SUMMARY_ID), open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        apply(context, summary, subappId)
        manager.notify(subappId, SUMMARY_ID, summary.build())
    }

    /** Removes the group summary once the subapp has no notification left besides [removedId]. */
    fun removeEmptyGroup(context: Context, subappId: String, removedId: Int) {
        val active = context.getSystemService(NotificationManager::class.java).activeNotifications
        if (active.none { it.tag == subappId && it.id != removedId && it.id != SUMMARY_ID && it.notification.group == group(subappId) }) {
            NotificationManagerCompat.from(context).cancel(subappId, SUMMARY_ID)
        }
    }

    private fun group(subappId: String) = "subapp:$subappId"
}
