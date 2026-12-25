package com.wynh.appapp.ai

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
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
import com.wynh.appapp.host.runtimeHost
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
        // Views and colours come from the host's dialog context: the activity's own theme can still hold the
        // day/night state from before the subapp chose its theme (the activity handles uiMode itself).
        val ui = activity.runtimeHost?.dialogContext(activity) ?: activity
        val dialog = when {
            providerId == "openrouter" -> keyEntry(activity, ui, appName, R.string.ai_sheet_openrouter, "OpenRouter", ai.openRouterConnected,
                "OpenRouter", "https://openrouter.ai/settings/keys") { key ->
                ai.saveOpenRouterKey(key)
                if (!ai.registry.exposed().connected) ai.setExposure("openrouter")
            }
            providerId == "gemini" -> keyEntry(activity, ui, appName, R.string.ai_sheet_gemini, "Gemini", ai.geminiConnected,
                "AI Studio", "https://aistudio.google.com/apikey") { key ->
                ai.saveGeminiKey(key)
                if (!ai.registry.exposed().connected) ai.setExposure("gemini")
            }
            providerId == ClaudeInferenceRepository.ID -> keyEntry(activity, ui, appName, R.string.ai_sheet_claude, "Claude", ai.claudeConnected,
                "Claude Console", "https://platform.claude.com/settings/keys") { key ->
                ai.saveClaudeKey(key)
                if (!ai.registry.exposed().connected) ai.setExposure(ClaudeInferenceRepository.ID)
            }
            providerId == NEW_CUSTOM || CustomEndpoint.isCustomProviderId(providerId) -> customEntry(activity, ui, ai, appName, existing)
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
        ui: Context,
        appName: String,
        title: Int,
        providerName: String,
        replacing: Boolean,
        linkLabel: String,
        keyUrl: String,
        save: suspend (String) -> Unit
    ): AlertDialog {
        val layout = fieldLayout(ui, ui.getString(R.string.ai_sheet_key_hint_named, providerName), password = true)
        val field = layout.input
        val form = padded(ui).apply {
            addView(layout)
            addView(helperRow(activity, ui, linkLabel, keyUrl, layout), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = (4 * resources.displayMetrics.density).toInt()
            })
        }
        return verifyDialog(
            activity = activity,
            ui = ui,
            title = ui.getString(title, ui.getString(if (replacing) R.string.ai_sheet_replace else R.string.ai_sheet_add)),
            message = ui.getString(R.string.ai_sheet_key_message, appName),
            form = form,
            errorField = { layout },
            verify = { save(field.text?.toString().orEmpty()) },
            onClosed = { field.text?.clear() }
        )
    }

    /** "Need an API key? <Link> ↗", as in App²'s own key dialogs. */
    private fun helperRow(activity: ComponentActivity, ui: Context, label: String, url: String, input: TextInputLayout): View {
        val density = activity.resources.displayMetrics.density
        val muted = MaterialColors.getColor(ui, com.google.android.material.R.attr.colorOnSurfaceVariant, 0)
        val accent = MaterialColors.getColor(ui, androidx.appcompat.R.attr.colorPrimary, 0)
        return LinearLayout(ui).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (44 * density).toInt()
            addView(TextView(ui).apply {
                setText(R.string.ai_sheet_need_key); textSize = 13f; setTextColor(muted)
            })
            addView(TextView(ui).apply {
                text = "$label ↗"; textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(accent)
                setPadding((6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt())
                val outValue = TypedValue()
                if (ui.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)) setBackgroundResource(outValue.resourceId)
                isClickable = true; isFocusable = true
                setOnClickListener {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { input.error = ui.getString(R.string.ai_sheet_no_browser) }
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = (2 * density).toInt() })
        }
    }

    private fun customEntry(activity: ComponentActivity, ui: Context, ai: SubappAiScope, appName: String, existing: CustomEndpoint?): AlertDialog {
        val editing = existing != null
        val nameLayout = fieldLayout(ui, ui.getString(R.string.ai_sheet_name_hint))
        val nameField = nameLayout.input.apply { setText(existing?.displayName.orEmpty()) }
        val urlLayout = fieldLayout(ui, ui.getString(R.string.ai_sheet_url_hint))
        val urlField = urlLayout.input.apply { setText(existing?.baseUrl.orEmpty()) }
        val keyLayout = fieldLayout(
            ui,
            ui.getString(if (editing) R.string.ai_sheet_key_hint_edit else R.string.ai_sheet_key_hint),
            password = true
        )
        val keyField = keyLayout.input
        val gap = (8 * activity.resources.displayMetrics.density).toInt()
        val form = padded(ui).apply {
            addView(nameLayout)
            addView(urlLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
            addView(keyLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
        }
        return verifyDialog(
            activity = activity,
            ui = ui,
            title = ui.getString(if (editing) R.string.ai_sheet_custom_edit else R.string.ai_sheet_custom_add),
            message = ui.getString(R.string.ai_sheet_custom_message, appName),
            form = form,
            errorField = { e -> if ((e as? ApiFailure)?.kind == ApiFailure.Kind.AUTHENTICATION) keyLayout else urlLayout },
            verify = {
                LocalNetworkAccess.ensure(activity, urlField.text?.toString().orEmpty())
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
        val density = resources.displayMetrics.density
        setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
    }

    /** An outlined field as in App²'s own dialogs; [url] sets the keyboard for an address. */
    private fun fieldLayout(context: Context, hint: String, password: Boolean = false): TextInputLayout {
        val layout = LayoutInflater.from(context).inflate(R.layout.ai_sheet_text_field, null) as TextInputLayout
        layout.hint = hint
        if (password) layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        layout.findViewById<TextInputEditText>(R.id.ai_sheet_field_edit).apply {
            // Single-line first: it would otherwise undo the masking that the password input type installs.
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
        return layout
    }

    private val TextInputLayout.input: TextInputEditText get() = findViewById(R.id.ai_sheet_field_edit)

    private fun verifyDialog(
        activity: ComponentActivity,
        ui: Context,
        title: String,
        message: String,
        form: View,
        errorField: (Exception) -> TextInputLayout,
        verify: suspend () -> Unit,
        onClosed: () -> Unit
    ): AlertDialog {
        val builder = MaterialAlertDialogBuilder(ui).setTitle(title).setMessage(message).setView(form)
            .setNegativeButton(R.string.ai_sheet_cancel, null)
            .setPositiveButton(R.string.ai_sheet_verify, null)
        val entry = builder.create()
        var job: Job? = null
        var lastError: TextInputLayout? = null
        entry.setOnDismissListener { job?.cancel(); onClosed() }
        entry.setOnShowListener {
            val save = entry.getButton(AlertDialog.BUTTON_POSITIVE)
            val density = activity.resources.displayMetrics.density
            (save as? MaterialButton)?.apply {
                backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(ui, androidx.appcompat.R.attr.colorPrimary, 0))
                setTextColor(MaterialColors.getColor(ui, com.google.android.material.R.attr.colorOnPrimary, 0))
                cornerRadius = (24 * density).toInt()
                setPadding((18 * density).toInt(), paddingTop, (18 * density).toInt(), paddingBottom)
            }
            (entry.getButton(AlertDialog.BUTTON_NEGATIVE) as? MaterialButton)
                ?.setTextColor(MaterialColors.getColor(ui, com.google.android.material.R.attr.colorOnSurfaceVariant, 0))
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
                        lastError = errorField(e).apply { error = e.message ?: ui.getString(R.string.ai_sheet_failed) }
                        save.isEnabled = true
                        save.setText(R.string.ai_sheet_verify)
                    }
                }
            }
        }
        return entry
    }
}
