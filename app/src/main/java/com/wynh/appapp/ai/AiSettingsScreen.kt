package com.wynh.appapp.ai

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.wynh.appapp.R
import java.util.WeakHashMap

/**
 * Settings → AI on its own, shown over the subapp that asked for it (`ai.openSettings()`), so the
 * user connects a provider without leaving the app. It is the same card as library Settings → AI;
 * connection changes reach the page through the usual `app2:ai:connection` event.
 */
object AiSettingsScreen {
    private val open = WeakHashMap<ComponentActivity, Dialog>()

    /**
     * Shows the screen over [activity]; a second call while it is open keeps the one already shown (and its
     * [onClosed]). [onClosed] runs after the screen is gone, so a dialog it opens is not hidden behind it.
     */
    fun show(activity: ComponentActivity, onClosed: () -> Unit = {}) {
        if (open[activity]?.isShowing == true) return
        val dialog = Dialog(activity, R.style.Theme_AppApp_FullScreenDialog)
        dialog.setContentView(R.layout.dialog_ai_settings)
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
        job = AiSettingsController.bind(activity, dialog, expand = true)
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
