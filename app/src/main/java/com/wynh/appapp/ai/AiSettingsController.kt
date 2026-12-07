package com.wynh.appapp.ai

import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wynh.appapp.R
import com.google.android.material.textfield.TextInputLayout
import com.wynh.appapp.ai.auth.AuthPhase
import com.wynh.appapp.ai.network.ApiFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

object AiSettingsController {
    /** Whether the AI card is expanded; kept for the process so reopening Settings keeps the choice. */
    private var expanded = false

    /** One service row in the AI card. A service is listed only once it is added (or being added). */
    private class Service(
        val id: String,
        val name: String,
        val group: View,
        val added: () -> Boolean,
        val render: () -> Unit,
        val canAddMore: () -> Boolean = { !added() },
        val start: () -> Unit
    )

    fun bind(activity: ComponentActivity, dialog: Dialog): Job? {
        val ai = (activity.application as AppAiApplication).ai
        val status = dialog.findViewById<TextView>(R.id.settings_tv_ai_status) ?: return null
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_ai_connection)
        val primary = dialog.findViewById<MaterialButton>(R.id.settings_btn_ai_signin)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_ai_more)
        var checking = false
        var feedback: String? = null

        fun render() {
            val state = ai.auth.state.value
            val active = state.accounts.firstOrNull { it.clientId == state.activeClientId }
            val busy = state.phase != AuthPhase.IDLE || checking
            connection.text = when {
                checking -> "Checking connection…"
                state.phase != AuthPhase.IDLE -> "Connecting…"
                active?.canInfer == true -> "Connected"
                active?.signedIn == true -> "Access unavailable"
                active != null -> "Sign-in required"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(activity,
                if (active?.canInfer == true && !busy) R.color.accent_green else R.color.on_surface_muted))
            status.text = feedback ?: state.message ?: when {
                state.phase == AuthPhase.RESTORING -> "Restoring your saved connection…"
                active?.canInfer == true -> "${active.label}\nAvailable to all your apps."
                active?.signedIn == true -> "Signed in, but ChatGPT plan usage is not enabled."
                active != null -> "Sign in again to reconnect ${active.label}."
                else -> "Connect your account to use AI in your apps."
            }
            primary.text = when {
                checking -> "Checking…"
                state.phase != AuthPhase.IDLE -> "Connecting…"
                active?.canInfer == true -> "Check connection"
                active != null -> "Reconnect ChatGPT"
                else -> "Connect ChatGPT"
            }
            val connected = active?.canInfer == true
            primary.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, if (connected) R.color.surface_variant else R.color.primary)
            )
            primary.setTextColor(
                ContextCompat.getColor(activity, if (connected) R.color.on_surface else R.color.on_primary)
            )
            primary.isEnabled = !busy
            more.isEnabled = !busy
        }

        fun signIn() {
            feedback = null
            val state = ai.auth.state.value
            val current = state.accounts.firstOrNull { it.clientId == state.activeClientId }
                ?: state.accounts.singleOrNull()
            ai.beginSignIn(current?.clientId)
            render()
            activity.lifecycleScope.launch {
                try {
                    val url = ai.nextAuthorizationUrl()
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: Exception) {
                    feedback = e.message ?: "Could not open ChatGPT sign-in."
                }
                render()
            }
        }

        fun checkConnection() {
            checking = true
            feedback = "Loading available models…"
            render()
            activity.lifecycleScope.launch {
                try {
                    val model = ai.models().firstOrNull() ?: error("No models are available for this account.")
                    feedback = "Checking ${model.displayName}…"
                    render()
                    ai.check(model.slug)
                    feedback = "Connection verified with ${model.displayName}."
                } catch (e: Exception) {
                    feedback = e.message ?: "The connection check failed."
                } finally {
                    checking = false
                    render()
                }
            }
        }

        fun recoverCredentials() {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Reset saved ChatGPT sign-in?")
                .setMessage("This clears AppApp’s saved ChatGPT accounts and tokens from this device. It does not revoke access at ChatGPT.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset credentials") { _, _ -> activity.lifecycleScope.launch {
                    ai.cancelProvider("chatgpt")
                    ai.inference.clearCatalog()
                    feedback = runCatching { ai.auth.resetLocalCredentials() }
                        .fold({ "Saved credentials removed. You can connect again." }, { it.message })
                    render()
                } }.show()
        }

        primary.setOnClickListener {
            val state = ai.auth.state.value
            val active = state.accounts.firstOrNull { it.clientId == state.activeClientId }
            if (active?.canInfer == true) checkConnection() else signIn()
        }
        more.setOnClickListener {
            val state = ai.auth.state.value
            val active = state.accounts.firstOrNull { it.clientId == state.activeClientId }
            PopupMenu(activity, more).apply {
                if (active?.signedIn == true) menu.add(0, 2, 0, "Sign out")
                menu.add(0, 3, 1, "Reset saved sign-in")
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        2 -> activity.lifecycleScope.launch {
                            feedback = runCatching { ai.signOut() }
                                .fold({ it }, { it.message ?: "Could not sign out." })
                            render()
                        }
                        3 -> recoverCredentials()
                    }
                    true
                }
                show()
            }
        }
        val pending = mutableSetOf<String>()
        val services = listOf(
            Service("chatgpt", "ChatGPT", dialog.findViewById(R.id.settings_group_chatgpt), {
                val state = ai.auth.state.value
                state.accounts.isNotEmpty() || state.phase != AuthPhase.IDLE || "chatgpt" in pending
            }, ::render) { signIn() },
            bindOpenRouter(activity, dialog),
            bindGemini(activity, dialog),
            bindCustomEndpoints(activity, dialog)
        )
        val renderShell = bindShell(activity, dialog, services, pending)
        return activity.lifecycleScope.launch {
            ai.connectionChanges.collect {
                services.forEach { it.render() }
                renderShell()
            }
        }
    }

    private fun bindGemini(activity: ComponentActivity, dialog: Dialog): Service {
        val ai = (activity.application as AppAiApplication).ai
        val status = dialog.findViewById<TextView>(R.id.settings_tv_gemini_status)
        val keyButton = dialog.findViewById<MaterialButton>(R.id.settings_btn_gemini_key)
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_gemini_connection)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_gemini_more)
        var busy = false
        var feedback: String? = null
        fun render() {
            keyButton.text = if (busy) "Checking…" else "Check connection"
            keyButton.isEnabled = !busy && ai.geminiConnected
            more.isEnabled = !busy && !ai.geminiRestoring
            connection.text = when {
                ai.geminiRestoring -> "Connecting…"
                ai.geminiConnected -> "Connected"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(activity,
                if (ai.geminiConnected) R.color.accent_green else R.color.on_surface_muted))
            status.text = feedback ?: when {
                ai.geminiRestoring -> "Restoring connection…"
                ai.geminiConnected -> "Key saved. Available to your apps."
                else -> ai.geminiMessage.orEmpty()
            }
        }
        fun runOperation(message: String, operation: suspend () -> String?) {
            busy = true; feedback = message; render()
            activity.lifecycleScope.launch {
                try { feedback = operation() }
                catch (e: Exception) { feedback = e.message ?: "Gemini operation failed." }
                finally { busy = false; render() }
            }
        }
        fun openEntry() {
            val editing = ai.geminiConnected
            val (input, field) = fieldLayout(activity, "Gemini API key", password = true)
            val form = keyEntryForm(activity, input, "AI Studio", "https://aistudio.google.com/apikey", "Install a browser to open Google AI Studio.")
            showVerifyDialog(activity,
                title = if (editing) "Replace Gemini key" else "Add Gemini",
                message = "Paste a key from Google AI Studio. It is verified by listing models, without generating text, and stored encrypted on this device.",
                form = form,
                errorField = { input },
                verify = {
                    val count = ai.saveGeminiKey(field.text?.toString().orEmpty())
                    preferNewlyAdded(ai, "gemini")
                    "Verified · $count models available."
                },
                onSaved = { feedback = it; render() },
                onClosed = { field.text?.clear() })
        }
        keyButton.setOnClickListener {
            runOperation("Checking connection…") { "Verified · ${ai.checkGemini()} models available." }
        }
        more.setOnClickListener {
            PopupMenu(activity, more).apply {
                menu.add(0, 1, 0, "Replace key")
                menu.add(0, 2, 1, "Remove saved key")
                setOnMenuItemClickListener { item ->
                    if (item.itemId == 1) openEntry()
                    else MaterialAlertDialogBuilder(activity).setTitle("Remove saved Gemini key?")
                        .setMessage("Cancels unfinished Gemini requests. Completed results remain available for saving. The key is not revoked in Google AI Studio.")
                        .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                            runOperation("Removing key…") { ai.removeGeminiKey(); null }
                        }.show()
                    true
                }
                show()
            }
        }
        render()
        return Service("gemini", "Gemini", dialog.findViewById(R.id.settings_group_gemini),
            { ai.geminiConnected || ai.geminiRestoring || busy }, ::render) { openEntry() }
    }

    private fun bindCustomEndpoints(activity: ComponentActivity, dialog: Dialog): Service {
        val ai = (activity.application as AppAiApplication).ai
        val container = dialog.findViewById<android.widget.LinearLayout>(R.id.settings_group_custom)
        val busyIds = mutableSetOf<String>()
        val feedbackById = mutableMapOf<String, String>()

        lateinit var render: () -> Unit

        fun openEntry(existing: com.wynh.appapp.ai.network.CustomEndpoint? = null) {
            val editing = existing != null
            val (nameLayout, nameField) = fieldLayout(activity, "Name (optional), such as DFKI server", password = false)
            nameField.apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
                setText(existing?.alias.orEmpty())
                filters = arrayOf(android.text.InputFilter.LengthFilter(com.wynh.appapp.ai.network.CustomEndpoint.MAX_ALIAS))
            }
            val (urlLayout, urlField) = fieldLayout(activity, "Base URL (https://…/v1, or http:// on a private network)", password = false)
            urlField.setText(existing?.baseUrl.orEmpty())
            val (keyLayout, keyField) = fieldLayout(activity, if (editing) "API key (leave empty to keep the current key)" else "API key", password = true)
            val form = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                val density = activity.resources.displayMetrics.density
                val pad = (20 * density).toInt()
                setPadding(pad, (8 * density).toInt(), pad, 0)
                addView(nameLayout)
                addView(urlLayout, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * activity.resources.displayMetrics.density).toInt() })
                addView(keyLayout, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * activity.resources.displayMetrics.density).toInt() })
            }
            var savedId: String? = existing?.providerId
            showVerifyDialog(activity,
                title = if (editing) "Edit custom endpoint" else "Add custom endpoint",
                message = "Works with any OpenAI-compatible service. The URL and key are verified by listing the service's models, then stored encrypted on this device.",
                form = form,
                errorField = { e -> when {
                    (e as? ApiFailure)?.kind == ApiFailure.Kind.AUTHENTICATION -> keyLayout
                    e.message?.startsWith("Keep the name") == true -> nameLayout
                    else -> urlLayout
                } },
                verify = {
                    val (id, count) = ai.saveCustomEndpoint(
                        urlField.text?.toString().orEmpty(),
                        keyField.text?.toString().orEmpty(),
                        nameField.text?.toString(),
                        existing?.providerId
                    )
                    savedId = id
                    preferNewlyAdded(ai, id)
                    "Verified · $count models available."
                },
                onSaved = { msg -> savedId?.let { feedbackById[it] = msg }; render() },
                onClosed = { keyField.text?.clear() })
        }

        fun runOperation(endpointId: String, message: String, operation: suspend () -> String?) {
            busyIds += endpointId
            feedbackById[endpointId] = message
            render()
            activity.lifecycleScope.launch {
                try {
                    val result = operation()
                    if (result != null) feedbackById[endpointId] = result else feedbackById.remove(endpointId)
                } catch (e: Exception) {
                    feedbackById[endpointId] = e.message ?: "Custom endpoint operation failed."
                } finally {
                    busyIds -= endpointId
                    render()
                }
            }
        }

        render = {
            container.removeAllViews()
            val endpoints = ai.customEndpoints
            if (ai.customRestoring && endpoints.isEmpty()) {
                val row = activity.layoutInflater.inflate(R.layout.item_settings_custom_endpoint, container, false)
                row.findViewById<TextView>(R.id.item_custom_title).text = com.wynh.appapp.ai.network.CustomEndpoint.DEFAULT_NAME
                row.findViewById<TextView>(R.id.item_custom_connection).apply {
                    text = "Connecting…"
                    setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
                }
                row.findViewById<TextView>(R.id.item_custom_status).text = "Restoring connection…"
                row.findViewById<MaterialButton>(R.id.item_custom_check).isEnabled = false
                row.findViewById<ImageButton>(R.id.item_custom_more).isEnabled = false
                container.addView(row)
            } else {
                for (endpoint in endpoints) {
                    val id = endpoint.providerId
                    val isBusy = id in busyIds
                    val row = activity.layoutInflater.inflate(R.layout.item_settings_custom_endpoint, container, false)
                    val title = row.findViewById<TextView>(R.id.item_custom_title)
                    val connection = row.findViewById<TextView>(R.id.item_custom_connection)
                    val status = row.findViewById<TextView>(R.id.item_custom_status)
                    val checkButton = row.findViewById<MaterialButton>(R.id.item_custom_check)
                    val more = row.findViewById<ImageButton>(R.id.item_custom_more)

                    title.text = endpoint.displayName
                    connection.text = "Connected"
                    connection.setTextColor(ContextCompat.getColor(activity, R.color.accent_green))
                    status.text = listOfNotNull(endpoint.baseUrl, feedbackById[id]).joinToString("\n")
                    checkButton.text = if (isBusy) "Checking…" else "Check connection"
                    checkButton.isEnabled = !isBusy
                    more.isEnabled = !isBusy && !ai.customRestoring

                    checkButton.setOnClickListener {
                        runOperation(id, "Checking connection…") { "Verified · ${ai.checkCustomEndpoint(id)} models available." }
                    }
                    more.setOnClickListener {
                        PopupMenu(activity, more).apply {
                            menu.add(0, 1, 0, "Edit endpoint")
                            menu.add(0, 2, 1, "Remove custom endpoint")
                            setOnMenuItemClickListener { item ->
                                if (item.itemId == 1) openEntry(endpoint)
                                else MaterialAlertDialogBuilder(activity).setTitle("Remove ${endpoint.displayName}?")
                                    .setMessage("Cancels unfinished requests to it. Completed results remain available for saving. The key is not revoked at the service.")
                                    .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                                        runOperation(id, "Removing…") { ai.removeCustomEndpoint(id); null }
                                    }.show()
                                true
                            }
                            show()
                        }
                    }
                    container.addView(row)
                }
            }
        }

        render()
        // Listed only once saved: setup and its errors happen in the dialog, so a failed attempt adds nothing.
        return Service(
            id = "custom",
            name = "Custom endpoint",
            group = container,
            added = { ai.customConnected || ai.customRestoring || busyIds.isNotEmpty() },
            render = render,
            canAddMore = { ai.customEndpoints.size < com.wynh.appapp.ai.network.CustomEndpoint.MAX_ENDPOINTS },
            start = { openEntry(null) }
        )
    }

    private fun bindOpenRouter(activity: ComponentActivity, dialog: Dialog): Service {
        val ai = (activity.application as AppAiApplication).ai
        val status = dialog.findViewById<TextView>(R.id.settings_tv_openrouter_status)
        val keyButton = dialog.findViewById<MaterialButton>(R.id.settings_btn_openrouter_key)
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_openrouter_connection)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_openrouter_more)
        val paid = dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_switch_openrouter_paid)
        val exposureInput = dialog.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.settings_input_ai_exposure)
        val exposureDropdown = dialog.findViewById<com.google.android.material.textfield.MaterialAutoCompleteTextView>(R.id.settings_dropdown_ai_exposure)
        val exposureStatus = dialog.findViewById<TextView>(R.id.settings_tv_ai_exposure)
        var exposureChoices = emptyList<ExposedProvider>()
        var busy = false
        var feedback: String? = null
        fun render() {
            keyButton.text = if (busy) "Checking…" else "Check connection"
            keyButton.isEnabled = !busy && ai.openRouterConnected
            more.isEnabled = !busy && !ai.openRouterRestoring
            connection.text = when {
                ai.openRouterRestoring -> "Connecting…"
                ai.openRouterConnected -> "Connected"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(activity,
                if (ai.openRouterConnected) R.color.accent_green else R.color.on_surface_muted))
            paid.isEnabled = !busy && !ai.openRouterRestoring
            status.text = feedback ?: when {
                ai.openRouterRestoring -> "Restoring connection…"
                ai.openRouterConnected -> "Key saved. Available to your apps."
                else -> ai.openRouterMessage.orEmpty()
            }
            val choices = ai.registry.selectableExposures()
            if (choices != exposureChoices) {
                exposureDropdown.dismissDropDown()
                exposureChoices = choices
                exposureDropdown.setSimpleItems(choices.map { it.name }.toTypedArray())
            }
            exposureInput.isEnabled = choices.isNotEmpty()
            val current = ai.registry.exposed()
            val selected = when {
                choices.isEmpty() -> "No providers connected"
                ai.exposure == "combined" && choices.none { it.id == "combined" } -> "Combined (one provider connected)"
                !current.connected -> "${current.name} (not connected)"
                ai.exposure == "combined" -> "Combined"
                else -> current.name
            }
            if (exposureDropdown.text.toString() != selected) exposureDropdown.setText(selected, false)
            exposureStatus.text = when {
                choices.isEmpty() -> "Connect a provider above to make AI available to subapps."
                !ai.registry.exposed().connected -> "Not connected. Set up the selected provider above."
                ai.exposure == "combined" -> "Subapps see one model list from connected providers. Each model is labeled by source."
                else -> "Subapps see only ${ai.registry.exposed().name}. Other connections stay saved."
            }
        }
        fun runOperation(message: String, operation: suspend () -> String?) {
            busy = true; feedback = message; render()
            activity.lifecycleScope.launch {
                try { feedback = operation() }
                catch (e: Exception) { feedback = e.message ?: "OpenRouter operation failed." }
                finally { busy = false; render() }
            }
        }
        fun openEntry() {
            val editing = ai.openRouterConnected
            val (input, field) = fieldLayout(activity, "OpenRouter API key", password = true)
            val form = keyEntryForm(activity, input, "OpenRouter", "https://openrouter.ai/settings/keys", "Install a browser to open OpenRouter.")
            showVerifyDialog(activity,
                title = if (editing) "Replace OpenRouter key" else "Add OpenRouter",
                message = "Paste a key from your OpenRouter account. It is verified without generating text or spending credits, and stored encrypted on this device.",
                form = form,
                errorField = { input },
                verify = {
                    ai.saveOpenRouterKey(field.text?.toString().orEmpty())
                    preferNewlyAdded(ai, "openrouter")
                    "Key verified and saved."
                },
                onSaved = { feedback = it; render() },
                onClosed = { field.text?.clear() })
        }
        keyButton.setOnClickListener {
            runOperation("Checking connection…") { ai.checkOpenRouter(); "Connection verified." }
        }
        paid.isChecked = ai.allowPaidModels
        paid.setOnCheckedChangeListener { _, enabled ->
            ai.setAllowPaid(enabled)
            feedback = if (enabled) "Paid models enabled. Generation can spend OpenRouter credits." else "Only explicitly free models are available."
            render()
        }
        exposureDropdown.setOnItemClickListener { _, _, index, _ ->
            val selected = exposureChoices.getOrNull(index) ?: return@setOnItemClickListener
            if (ai.registry.selectableExposures().none { it.id == selected.id }) { render(); return@setOnItemClickListener }
            ai.setExposure(selected.id)
            render()
        }
        more.setOnClickListener {
            PopupMenu(activity, more).apply {
                menu.add(0, 1, 0, "Replace key")
                menu.add(0, 2, 1, "Remove saved key")
                setOnMenuItemClickListener { item ->
                    if (item.itemId == 1) openEntry()
                    else MaterialAlertDialogBuilder(activity).setTitle("Remove saved OpenRouter key?")
                        .setMessage("Cancels unfinished OpenRouter requests. Completed results remain available for saving. The key is not revoked at OpenRouter.")
                        .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                            runOperation("Removing key…") { ai.removeOpenRouterKey(); null }
                        }.show()
                    true
                }
                show()
            }
        }
        render()
        return Service("openrouter", "OpenRouter", dialog.findViewById(R.id.settings_group_openrouter),
            { ai.openRouterConnected || ai.openRouterRestoring || busy }, ::render) { openEntry() }
    }

    private fun fieldLayout(activity: ComponentActivity, hint: String, password: Boolean = false): Pair<TextInputLayout, com.google.android.material.textfield.TextInputEditText> {
        val layout = activity.layoutInflater.inflate(R.layout.item_settings_text_field, null) as TextInputLayout
        layout.hint = hint
        if (password) layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        val field = layout.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.settings_field_edit).apply {
            // Single-line first: setSingleLine() replaces the transformation method, which would
            // otherwise undo the password masking that setInputType() installs.
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or if (password)
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD else android.text.InputType.TYPE_TEXT_VARIATION_URI
            if (password) {
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                typeface = android.graphics.Typeface.DEFAULT
            }
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        return layout to field
    }

    private fun keyEntryForm(
        activity: ComponentActivity,
        input: TextInputLayout,
        linkLabel: String,
        url: String,
        noBrowserMessage: String
    ): View {
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val topPad = (8 * density).toInt()
        val helperRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (44 * density).toInt()
            val prompt = TextView(activity).apply {
                text = "Need an API key?"
                textSize = 13f
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            }
            val link = TextView(activity).apply {
                text = "$linkLabel ↗"
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.primary))
                val hPad = (6 * density).toInt()
                val vPad = (8 * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                val outValue = android.util.TypedValue()
                if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)) {
                    setBackgroundResource(outValue.resourceId)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: android.content.ActivityNotFoundException) {
                        input.error = noBrowserMessage
                    }
                }
            }
            addView(prompt)
            addView(link, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (2 * density).toInt() })
        }
        return android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, topPad, pad, 0)
            addView(input)
            addView(helperRow, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * density).toInt() })
        }
    }

    /**
     * Entry dialog that verifies before closing. "Verify & save" keeps the dialog open while it checks;
     * a failure is shown on the field it concerns so the user can correct it in place. Only a verified,
     * saved service closes the dialog. Cancel (or dismissing) abandons an in-flight check.
     */
    private fun showVerifyDialog(
        activity: ComponentActivity,
        title: String,
        message: String,
        form: View,
        errorField: (Exception) -> TextInputLayout,
        verify: suspend () -> String,
        onSaved: (String) -> Unit,
        onClosed: () -> Unit
    ) {
        val entry = MaterialAlertDialogBuilder(activity).setTitle(title).setMessage(message).setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Verify & save", null).create()
        var job: Job? = null
        var lastError: TextInputLayout? = null
        entry.setOnDismissListener { job?.cancel(); onClosed() }
        entry.setOnShowListener {
            val density = activity.resources.displayMetrics.density
            val save = entry.getButton(AlertDialog.BUTTON_POSITIVE)
            (save as? MaterialButton)?.apply {
                backgroundTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.primary))
                setTextColor(ContextCompat.getColor(activity, R.color.on_primary))
                cornerRadius = (24 * density).toInt()
                val hPad = (18 * density).toInt()
                setPadding(hPad, paddingTop, hPad, paddingBottom)
            }
            (entry.getButton(AlertDialog.BUTTON_NEGATIVE) as? MaterialButton)?.setTextColor(
                ContextCompat.getColor(activity, R.color.on_surface_muted)
            )
            save.setOnClickListener {
                lastError?.error = null
                save.isEnabled = false
                save.text = "Verifying…"
                job = activity.lifecycleScope.launch {
                    try {
                        val result = verify()
                        job = null
                        entry.dismiss()
                        onSaved(result)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = errorField(e).apply { error = e.message ?: "Verification failed." }
                        save.isEnabled = true
                        save.text = "Verify & save"
                    }
                }
            }
        }
        entry.show()
    }

    /** After the user adds a service, make it the one subapps see if the current choice is not connected. */
    private fun preferNewlyAdded(ai: AppAiManager, id: String) {
        if (!ai.registry.exposed().connected) ai.setExposure(id)
    }

    /** Collapsible card shell: summary header, the list of added services and the "Add AI service" menu. */
    private fun bindShell(activity: ComponentActivity, dialog: Dialog, services: List<Service>, pending: MutableSet<String>): () -> Unit {
        val ai = (activity.application as AppAiApplication).ai
        val header = dialog.findViewById<View>(R.id.settings_ai_header)
        val summary = dialog.findViewById<TextView>(R.id.settings_tv_ai_summary)
        val chevron = dialog.findViewById<ImageView>(R.id.settings_iv_ai_chevron)
        val body = dialog.findViewById<View>(R.id.settings_ai_body)
        val add = dialog.findViewById<MaterialButton>(R.id.settings_btn_ai_add)
        val exposure = dialog.findViewById<View>(R.id.settings_group_exposure)
        fun render() {
            val shown = services.filter { it.added() }
            services.forEach { it.group.visibility = if (it in shown) View.VISIBLE else View.GONE }
            add.visibility = if (services.any { it.canAddMore() }) View.VISIBLE else View.GONE
            add.text = "Add another service"
            val choices = ai.registry.selectableExposures()
            exposure.visibility = if (choices.size >= 2 || (choices.isNotEmpty() && !ai.registry.exposed().connected))
                View.VISIBLE else View.GONE
            // With nothing added there is nothing to expand: the header shows "+" and opens the Add menu.
            val open = expanded && shown.isNotEmpty()
            body.visibility = if (open) View.VISIBLE else View.GONE
            chevron.setImageResource(when {
                shown.isEmpty() -> R.drawable.ic_add
                open -> R.drawable.ic_arrow_up
                else -> R.drawable.ic_arrow_down
            })
            val connected = ai.registry.providers.filter { it.connected() }.map { it.name }
            val waiting = shown.filter { s ->
                if (s.id == "custom") !ai.customConnected
                else ai.registry.providers.none { it.id == s.id && it.connected() }
            }.map { it.name }
            val exposed = ai.registry.exposed()
            val restoring = ai.openRouterRestoring || ai.geminiRestoring || ai.customRestoring || ai.auth.state.value.phase == AuthPhase.RESTORING
            summary.text = when {
                restoring -> "Checking saved services…"
                shown.isEmpty() -> "No services added"
                connected.isEmpty() -> "${waiting.joinToString()} · not connected yet"
                !exposed.connected -> "${connected.joinToString()} · choose what apps see"
                connected.size == 1 -> "${connected.single()} · available to your apps"
                ai.exposure == "combined" -> "${connected.joinToString()} · apps see all"
                else -> "${connected.joinToString()} · apps see ${exposed.name}"
            } + if (connected.isNotEmpty() && waiting.isNotEmpty()) "\n${waiting.joinToString()} needs attention" else ""
            header.contentDescription = "AI services, ${summary.text}. " + when {
                shown.isEmpty() -> "Add a service"
                open -> "Collapse"
                else -> "Expand"
            }
        }
        fun showProviderPicker() {
            val content = activity.layoutInflater.inflate(R.layout.dialog_list_content, null)
            val list = content.findViewById<android.widget.LinearLayout>(R.id.dialog_list)
            val picker = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.ai_choose_service)
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .create()
            for (service in services.filter { it.canAddMore() }) {
                val (icon, description) = when (service.id) {
                    "chatgpt" -> R.drawable.ic_chatgpt to R.string.ai_chatgpt_summary
                    "openrouter" -> R.drawable.ic_openrouter to R.string.ai_openrouter_summary
                    "gemini" -> R.drawable.ic_gemini to R.string.ai_gemini_summary
                    else -> R.drawable.ic_terminal to R.string.ai_custom_summary
                }
                val row = com.wynh.appapp.databinding.ItemAppBackupActionBinding.inflate(activity.layoutInflater, list, true)
                row.backupActionIcon.setImageResource(icon)
                row.backupActionTitle.text = service.name
                row.backupActionSummary.setText(description)
                row.backupActionSummary.visibility = View.VISIBLE
                row.root.setOnClickListener {
                    picker.dismiss()
                    pending += service.id
                    expanded = true
                    render()
                    service.start()
                }
            }
            picker.show()
        }
        header.setOnClickListener {
            if (services.none { it.added() }) showProviderPicker()
            else { expanded = !expanded; render() }
        }
        add.setOnClickListener { showProviderPicker() }
        return ::render
    }
}
