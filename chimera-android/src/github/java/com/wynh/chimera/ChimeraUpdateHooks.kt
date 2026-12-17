package com.wynh.chimera

import android.content.Context
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.workspace.SubappRecord

internal object ChimeraUpdateHooks {
    const val available = true
    fun api(activity: AppCompatActivity, record: SubappRecord) = ChimeraUpdateBridge(activity, record)
    fun status(context: Context, record: SubappRecord) = ChimeraUpdates(context, record).status()
    fun open(activity: AppCompatActivity, record: SubappRecord, name: String, onClosed: () -> Unit) =
        ChimeraUpdateSheet(activity, ChimeraUpdates(activity, record), name).show(onClosed)
    fun onLaunch(activity: AppCompatActivity, record: SubappRecord, name: String, root: FrameLayout) =
        ChimeraUpdateBanner(activity, ChimeraUpdates(activity, record), name).checkOnLaunch(root)
}
