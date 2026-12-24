package com.wynh.appapp.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

/**
 * The Stop action of a timer notification. The page may be asleep or gone, so the stop time is
 * recorded here for the subapp to collect with `takeTimerStop`.
 */
class TimerNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val subappId = intent.getStringExtra(EXTRA_SUBAPP_ID) ?: return
        val id = intent.getIntExtra(EXTRA_ID, 0)
        NativeStorageBridge.recordTimerStop(context, subappId, id, System.currentTimeMillis())
        NotificationManagerCompat.from(context).cancel(subappId, id)
    }

    companion object {
        const val EXTRA_ID = "timer_notification_id"
        const val EXTRA_SUBAPP_ID = "timer_notification_subapp_id"
    }
}
