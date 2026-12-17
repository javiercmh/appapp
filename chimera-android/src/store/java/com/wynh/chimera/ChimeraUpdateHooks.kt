package com.wynh.chimera

import android.content.Context
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.wynh.appapp.host.SubappUpdateStatus
import com.wynh.appapp.workspace.SubappRecord

internal object ChimeraUpdateHooks {
    const val available = false
    fun api(activity: AppCompatActivity, record: SubappRecord): com.wynh.appapp.updates.SubappUpdateApi? = null
    fun status(context: Context, record: SubappRecord): SubappUpdateStatus? = null
    fun open(activity: AppCompatActivity, record: SubappRecord, name: String, onClosed: () -> Unit) = onClosed()
    fun onLaunch(activity: AppCompatActivity, record: SubappRecord, name: String, root: FrameLayout) = Unit
}
