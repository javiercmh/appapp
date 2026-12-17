package com.wynh.appapp.ai

import android.app.Dialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.wynh.appapp.R
import java.util.WeakHashMap

/**
 * Per-subapp AI services screen, shown over a running subapp (`ai.openSettings()`) or from that
 * subapp's library menu so each app manages only its own AI services. Connection changes reach
 * that app's page through `app2:ai:connection`.
 */
object AiSettingsScreen {
    private val open = WeakHashMap<ComponentActivity, Dialog>()

    /**
     * Shows the screen over [activity] for [appId]; a second call while it is open keeps the one already shown
     * (and its [onClosed]). [onClosed] runs after the screen is gone, so a dialog it opens is not hidden behind it.
     */
    fun show(
        activity: ComponentActivity,
        appId: String,
        title: String? = null,
        uiContext: Context = activity,
        onClosed: () -> Unit = {}
    ) {
        if (open[activity]?.isShowing == true) return
        val dialog = Dialog(uiContext, R.style.Theme_AppApp_FullScreenDialog)
        dialog.setContentView(R.layout.dialog_ai_settings)
        dialog.findViewById<TextView>(R.id.settings_ai_dialog_title).text =
            title ?: uiContext.getString(R.string.library_ai_services)
        dialog.findViewById<View>(R.id.settings_btn_close).setOnClickListener { dialog.dismiss() }
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() }
        }
        activity.lifecycle.addObserver(observer)
        var job: kotlinx.coroutines.Job? = null
        dialog.setOnDismissListener {
            job?.cancel()
            activity.lifecycle.removeObserver(observer)
            if (open[activity] === dialog) open.remove(activity)
            activity.window.decorView.post(onClosed)
        }
        open[activity] = dialog
        dialog.show()
        // Bound after show(), so a service picker it opens appears above this screen.
        job = AiSettingsController.bind(activity, dialog, appId, expand = true, uiContext = uiContext)
        dialog.window?.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val root = dialog.findViewById<View>(R.id.settings_root)
        val margin = root.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(margin + bars.left, margin + bars.top, margin + bars.right, margin + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }
}
