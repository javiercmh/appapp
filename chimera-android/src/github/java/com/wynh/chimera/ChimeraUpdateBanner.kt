package com.wynh.chimera

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlin.concurrent.thread

/** A quiet banner at the top: shown once per set of updates, after a background check on launch. */
class ChimeraUpdateBanner(private val activity: AppCompatActivity, private val updates: ChimeraUpdates, private val appName: String) {
    private var banner: View? = null

    fun checkOnLaunch(root: FrameLayout) {
        (activity as? ChimeraMainActivity)?.hideUpdateBanner = { remove(root) }
        if (!updates.due()) return
        thread(name = "chimera-update-launch-check") {
            val found = runCatching { updates.check() }.getOrNull() ?: return@thread
            if (found.any && !updates.dismissed(found)) root.post { if (!activity.isDestroyed && (activity as? ChimeraMainActivity)?.pageDrawsUpdates != true) show(root, found) }
        }
    }

    private fun show(root: FrameLayout, found: ChimeraUpdates.Found) {
        remove(root)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val text = TextView(activity).apply {
            text = activity.getString(R.string.updates_banner, appName)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        }
        val review = MaterialButton(activity).apply {
            setText(R.string.updates_review)
            setOnClickListener {
                remove(root)
                ChimeraUpdateSheet(activity, updates, appName).show(onClosed = {}, alreadyFound = found)
            }
        }
        val close = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.updates_dismiss)
            setOnClickListener { updates.dismiss(found); remove(root) }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(8), dp(8))
            addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(close); addView(review, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        val card = MaterialCardView(activity).apply { radius = dp(14).toFloat(); cardElevation = dp(6).toFloat(); addView(row) }
        val params = FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(12), dp(12), dp(12), 0) }
        ViewCompat.setOnApplyWindowInsetsListener(card) { _, insets ->
            params.topMargin = dp(12) + insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
            card.layoutParams = params
            insets
        }
        root.addView(card, params)
        ViewCompat.requestApplyInsets(card)
        banner = card
    }

    private fun remove(root: FrameLayout) { banner?.let { root.removeView(it) }; banner = null }
}
