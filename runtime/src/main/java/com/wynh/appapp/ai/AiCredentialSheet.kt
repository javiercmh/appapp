package com.wynh.appapp.ai

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.ClaudeInferenceRepository
import com.wynh.appapp.ai.network.CustomEndpoint
import com.wynh.appapp.runtime.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.WeakHashMap

/**
 * The only place a credential is typed. A subapp page asks for it with `ai.services.connect()` and
 * learns only the outcome, so a page can neither read nor capture a key. The sheet names the subapp
 * that asked and, for custom endpoints, the address the key will be sent to. A saved endpoint's URL
 * cannot change without typing its key again ([SubappAiScope.saveCustomEndpoint] enforces that too),
 * so a page cannot redirect a stored key to its own server.
 */
object AiCredentialSheet {
    private val open = WeakHashMap<ComponentActivity, Dialog>()

    /** Whether [providerId] is entered here (everything except the ChatGPT browser sign-in). */
    fun handles(providerId: String): Boolean =
        providerId == "openrouter" || providerId == "gemini" || providerId == ClaudeInferenceRepository.ID ||
            CustomEndpoint.isCustomProviderId(providerId) || providerId == NEW_CUSTOM

    /** [providerId] is a provider id, or [NEW_CUSTOM] for a new custom endpoint. */
    fun show(activity: ComponentActivity, ai: SubappAiScope, appName: String, providerId: String, onClosed: () -> Unit = {}): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (open[activity]?.isShowing == true) return false
        val existing = if (providerId == NEW_CUSTOM) null else ai.customEndpoint(providerId)
        val dialog = when {
            providerId == "openrouter" -> keyEntry(activity, appName, R.string.ai_sheet_openrouter, ai.openRouterConnected,
                "https://openrouter.ai/settings/keys") { key ->
                ai.saveOpenRouterKey(key)
                if (!ai.registry.exposed().connected) ai.setExposure("openrouter")
            }
            providerId == "gemini" -> keyEntry(activity, appName, R.string.ai_sheet_gemini, ai.geminiConnected,
                "https://aistudio.google.com/apikey") { key ->
                ai.saveGeminiKey(key)
                if (!ai.registry.exposed().connected) ai.setExposure("gemini")
            }
            providerId == ClaudeInferenceRepository.ID -> keyEntry(activity, appName, R.string.ai_sheet_claude, ai.claudeConnected,
                "https://console.anthropic.com/settings/keys") { key ->
                ai.saveClaudeKey(key)
                if (!ai.registry.exposed().connected) ai.setExposure(ClaudeInferenceRepository.ID)
            }
            providerId == NEW_CUSTOM || CustomEndpoint.isCustomProviderId(providerId) -> customEntry(activity, ai, appName, existing)
            else -> return false
        }
        dialog.setOnDismissListener {
            if (open[activity] === dialog) open.remove(activity)
            activity.window.decorView.post(onClosed)
        }
        open[activity] = dialog
        dialog.show()
        return true
    }

    const val NEW_CUSTOM = "custom:new"

    private fun keyEntry(
        activity: ComponentActivity,
        appName: String,
        title: Int,
        replacing: Boolean,
        keyUrl: String,
        save: suspend (String) -> Unit
    ): AlertDialog {
        val field = textField(activity, password = true)
        val layout = fieldLayout(activity, activity.getString(R.string.ai_sheet_key_hint), field, password = true)
        val form = padded(activity).apply { addView(layout) }
        return verifyDialog(
            activity = activity,
            title = activity.getString(title, activity.getString(if (replacing) R.string.ai_sheet_replace else R.string.ai_sheet_add)),
            message = activity.getString(R.string.ai_sheet_key_message, appName),
            form = form,
            errorField = { layout },
            neutral = activity.getString(R.string.ai_sheet_get_key) to {
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(keyUrl))) }
                    .onFailure { layout.error = activity.getString(R.string.ai_sheet_no_browser) }
            },
            verify = { save(field.text?.toString().orEmpty()) },
            onClosed = { field.text?.clear() }
        )
    }

    private fun customEntry(activity: ComponentActivity, ai: SubappAiScope, appName: String, existing: CustomEndpoint?): AlertDialog {
        val editing = existing != null
        val nameField = textField(activity, password = false).apply { setText(existing?.displayName.orEmpty()) }
        val urlField = textField(activity, password = false).apply { setText(existing?.baseUrl.orEmpty()) }
        val keyField = textField(activity, password = true)
        val urlLayout = fieldLayout(activity, activity.getString(R.string.ai_sheet_url_hint), urlField)
        val keyLayout = fieldLayout(
            activity,
            activity.getString(if (editing) R.string.ai_sheet_key_hint_edit else R.string.ai_sheet_key_hint),
            keyField, password = true
        )
        val gap = (8 * activity.resources.displayMetrics.density).toInt()
        val form = padded(activity).apply {
            addView(fieldLayout(activity, activity.getString(R.string.ai_sheet_name_hint), nameField))
            addView(urlLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
            addView(keyLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
        }
        return verifyDialog(
            activity = activity,
            title = activity.getString(if (editing) R.string.ai_sheet_custom_edit else R.string.ai_sheet_custom_add),
            message = activity.getString(R.string.ai_sheet_custom_message, appName),
            form = form,
            errorField = { e -> if ((e as? ApiFailure)?.kind == ApiFailure.Kind.AUTHENTICATION) keyLayout else urlLayout },
            verify = {
                val id = ai.saveCustomEndpoint(
                    urlField.text?.toString().orEmpty(),
                    keyField.text?.toString().orEmpty(),
                    alias = nameField.text?.toString(),
                    endpointId = existing?.providerId
                ).first
                if (!ai.registry.exposed().connected) ai.setExposure(id)
            },
            onClosed = { keyField.text?.clear() }
        )
    }

    private fun padded(context: Context) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (20 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, 0)
    }

    private fun textField(context: Context, password: Boolean) = TextInputEditText(context).apply {
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or
            if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
        if (password) {
            transformationMethod = PasswordTransformationMethod.getInstance()
            typeface = android.graphics.Typeface.DEFAULT
        }
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }

    private fun fieldLayout(context: Context, hint: String, field: View, password: Boolean = false) =
        TextInputLayout(context).apply {
            this.hint = hint
            if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            addView(field)
        }

    private fun verifyDialog(
        activity: ComponentActivity,
        title: String,
        message: String,
        form: View,
        errorField: (Exception) -> TextInputLayout,
        neutral: Pair<String, () -> Unit>? = null,
        verify: suspend () -> Unit,
        onClosed: () -> Unit
    ): AlertDialog {
        val builder = MaterialAlertDialogBuilder(activity).setTitle(title).setMessage(message).setView(form)
            .setNegativeButton(R.string.ai_sheet_cancel, null)
            .setPositiveButton(R.string.ai_sheet_verify, null)
        if (neutral != null) builder.setNeutralButton(neutral.first, null)
        val entry = builder.create()
        var job: Job? = null
        var lastError: TextInputLayout? = null
        entry.setOnDismissListener { job?.cancel(); onClosed() }
        entry.setOnShowListener {
            val save = entry.getButton(AlertDialog.BUTTON_POSITIVE)
            if (neutral != null) entry.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { neutral.second() }
            save.setOnClickListener {
                lastError?.error = null
                save.isEnabled = false
                save.setText(R.string.ai_sheet_verifying)
                job = activity.lifecycleScope.launch {
                    try {
                        verify()
                        job = null
                        entry.dismiss()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = errorField(e).apply { error = e.message ?: activity.getString(R.string.ai_sheet_failed) }
                        save.isEnabled = true
                        save.setText(R.string.ai_sheet_verify)
                    }
                }
            }
        }
        return entry
    }
}
