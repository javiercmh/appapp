package com.wynh.appapp.ai

import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import com.wynh.appapp.R
import com.wynh.appapp.ai.auth.AuthPhase
import com.wynh.appapp.ai.network.ApiFailure
import com.wynh.appapp.ai.network.CustomEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.WeakHashMap

object AiSettingsController {
    const val CUSTOM_ADD_ID = CustomEndpoint.NEW_ID

    /** Whether the AI card is expanded per subapp; kept for the process so reopening Settings keeps the choice. */
    private val expandedByApp = HashMap<String, Boolean>()
    private val openFocused = WeakHashMap<ComponentActivity, Dialog>()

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

    /**
     * Binds the AI card in [dialog] for [appId]. [expand] opens it and, with no service added yet,
     * goes straight to the service picker; call it after [dialog] is shown so the picker appears above it.
     */
    fun bind(
        activity: ComponentActivity,
        dialog: Dialog,
        appId: String,
        expand: Boolean = false,
        uiContext: android.content.Context = activity
    ): Job? {
        val ai = (activity.application as AppAiApplication).ai.forApp(appId)
        if (expand) expandedByApp[appId] = true
        dialog.findViewById<TextView>(R.id.settings_tv_ai_status) ?: return null
        val pending = mutableSetOf<String>()
        val chatGpt = bindChatGpt(activity, ai, dialog, pending, uiContext = uiContext)
        val services = listOf(
            chatGpt,
            bindOpenRouter(activity, ai, dialog, uiContext = uiContext),
            bindGemini(activity, ai, dialog, uiContext = uiContext),
            bindClaude(activity, ai, dialog, uiContext = uiContext),
            bindCustomEndpoints(activity, ai, dialog, uiContext = uiContext)
        )
        val renderShell = bindShell(activity, ai, dialog, services, pending, openPicker = expand, uiContext = uiContext)
        return activity.lifecycleScope.launch {
            ai.connectionChanges.collect {
                services.forEach { it.render() }
                renderShell()
            }
        }
    }

    /**
     * Opens focused settings for a single [providerId] of [appId] over a subapp. Unconnected API-key providers
     * and adding another custom endpoint jump straight into their verify-and-save form.
     */
    fun showProviderDialog(
        activity: ComponentActivity,
        appId: String,
        providerId: String,
        uiContext: android.content.Context = activity,
        onClosed: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (openFocused[activity]?.isShowing == true) return
        val ai = (activity.application as AppAiApplication).ai.forApp(appId)
        val notifyClosed = { activity.window.decorView.post(onClosed) }

        if (providerId == CUSTOM_ADD_ID || (providerId == CustomEndpoint.LEGACY_ID && ai.customEndpoint(CustomEndpoint.LEGACY_ID) == null)) {
            openCustomEntry(activity, ai, existing = null, uiContext = uiContext, onSaved = { _, _ -> }, onClosed = { notifyClosed() })
            return
        }
        if (providerId == "openrouter" && !ai.openRouterConnected && !ai.openRouterRestoring) {
            openOpenRouterEntry(activity, ai, uiContext = uiContext, onSaved = {}, onClosed = { notifyClosed() })
            return
        }
        if (providerId == "gemini" && !ai.geminiConnected && !ai.geminiRestoring) {
            openGeminiEntry(activity, ai, uiContext = uiContext, onSaved = {}, onClosed = { notifyClosed() })
            return
        }
        if (providerId == "claude" && !ai.claudeConnected && !ai.claudeRestoring) {
            openClaudeEntry(activity, ai, uiContext = uiContext, onSaved = {}, onClosed = { notifyClosed() })
            return
        }

        val dialog = Dialog(uiContext, R.style.Theme_AppApp_FullScreenDialog)
        dialog.setContentView(R.layout.dialog_ai_settings)
        dialog.findViewById<View>(R.id.settings_btn_close).setOnClickListener { dialog.dismiss() }

        val customTarget = if (CustomEndpoint.isCustomProviderId(providerId)) ai.customEndpoint(providerId) else null
        dialog.findViewById<TextView>(R.id.settings_ai_dialog_title).text = when (providerId) {
            "chatgpt" -> "ChatGPT"
            "openrouter" -> "OpenRouter"
            "gemini" -> "Gemini"
            "claude" -> "Claude"
            else -> customTarget?.let(ai::customDisplayName) ?: CustomEndpoint.DEFAULT_NAME
        }
        dialog.findViewById<View>(R.id.settings_ai_section_label).visibility = View.GONE
        dialog.findViewById<View>(R.id.settings_ai_header).visibility = View.GONE
        dialog.findViewById<View>(R.id.settings_btn_ai_add).visibility = View.GONE
        dialog.findViewById<View>(R.id.ai_settings_note).visibility = View.GONE
        dialog.findViewById<View>(R.id.settings_ai_body).apply {
            visibility = View.VISIBLE
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = 0
        }

        val groups = listOf(
            "chatgpt" to dialog.findViewById<View>(R.id.settings_group_chatgpt),
            "openrouter" to dialog.findViewById<View>(R.id.settings_group_openrouter),
            "gemini" to dialog.findViewById<View>(R.id.settings_group_gemini),
            "claude" to dialog.findViewById<View>(R.id.settings_group_claude),
            "custom" to dialog.findViewById<View>(R.id.settings_group_custom)
        )
        val groupKey = if (CustomEndpoint.isCustomProviderId(providerId)) "custom" else providerId
        groups.forEach { (key, view) -> view.visibility = if (key == groupKey) View.VISIBLE else View.GONE }

        val onRemoved: () -> Unit = { if (dialog.isShowing) dialog.dismiss() }
        val service = when (groupKey) {
            "chatgpt" -> bindChatGpt(activity, ai, dialog, mutableSetOf(), uiContext = uiContext)
            "openrouter" -> bindOpenRouter(activity, ai, dialog, onRemoved, uiContext = uiContext)
            "gemini" -> bindGemini(activity, ai, dialog, onRemoved, uiContext = uiContext)
            "claude" -> bindClaude(activity, ai, dialog, onRemoved, uiContext = uiContext)
            else -> bindCustomEndpoints(activity, ai, dialog, onlyEndpointId = providerId, onRemoved = onRemoved, uiContext = uiContext)
        }
        hideTrailingDivider(service.group)

        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() }
        }
        activity.lifecycle.addObserver(observer)
        var job: Job? = null
        dialog.setOnDismissListener {
            job?.cancel()
            activity.lifecycle.removeObserver(observer)
            if (openFocused[activity] === dialog) openFocused.remove(activity)
            notifyClosed()
        }
        openFocused[activity] = dialog
        dialog.show()
        job = activity.lifecycleScope.launch {
            ai.connectionChanges.collect {
                service.render()
                if (groupKey == "custom") hideTrailingDivider(service.group)
            }
        }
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

    private fun hideTrailingDivider(container: View) {
        val group = container as? ViewGroup ?: return
        val last = (0 until group.childCount).map(group::getChildAt).lastOrNull() ?: return
        if (last is ViewGroup && last.childCount > 0) {
            val innerLast = last.getChildAt(last.childCount - 1)
            if (innerLast.layoutParams?.height in 1..4) innerLast.visibility = View.GONE
        } else if (last.layoutParams?.height in 1..4) {
            last.visibility = View.GONE
        }
    }

    private fun bindChatGpt(
        activity: ComponentActivity,
        ai: SubappAiScope,
        dialog: Dialog,
        pending: MutableSet<String>,
        uiContext: android.content.Context = activity
    ): Service {
        val status = dialog.findViewById<TextView>(R.id.settings_tv_ai_status)
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_ai_connection)
        val primary = dialog.findViewById<MaterialButton>(R.id.settings_btn_ai_signin)
        val modelsRow = dialog.findViewById<View>(R.id.settings_row_chatgpt_models)
        val modelsSummary = dialog.findViewById<TextView>(R.id.settings_tv_chatgpt_models_summary)
        val enabledSwitch = dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_switch_chatgpt_enabled)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_ai_more)
        var checking = false
        var feedback: String? = null

        fun render() {
            val state = ai.auth.state.value
            val active = state.accounts.firstOrNull { it.clientId == state.activeClientId }
            val busy = state.phase != AuthPhase.IDLE || checking
            val connected = active?.canInfer == true
            val enabled = connected && ai.isProviderEnabledForSubapps("chatgpt")
            val allowedCount = ai.allowedModels("chatgpt")?.size
            connection.text = when {
                checking -> "Checking connection…"
                state.phase != AuthPhase.IDLE -> "Connecting…"
                connected && enabled -> "Connected"
                connected -> "Hidden from this app"
                active?.signedIn == true -> "Access unavailable"
                active != null -> "Sign-in required"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(uiContext,
                if (connected && enabled && !busy) R.color.accent_green else R.color.on_surface_muted))
            status.text = feedback ?: state.message ?: when {
                state.phase == AuthPhase.RESTORING -> "Restoring your saved connection…"
                connected -> active.label
                active?.signedIn == true -> "Signed in, but ChatGPT plan usage is not enabled."
                active != null -> "Sign in again to reconnect ${active.label}."
                else -> "Connect your account to use AI in this app."
            }
            primary.visibility = if (connected) View.GONE else View.VISIBLE
            primary.text = when {
                state.phase != AuthPhase.IDLE -> "Connecting…"
                active != null -> "Reconnect ChatGPT"
                else -> "Connect ChatGPT"
            }
            primary.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(uiContext, R.color.primary)
            )
            primary.setTextColor(ContextCompat.getColor(uiContext, R.color.on_primary))
            primary.isEnabled = !busy
            enabledSwitch.visibility = if (connected) View.VISIBLE else View.GONE
            enabledSwitch.isEnabled = !busy && connected
            bindSwitchState(enabledSwitch, enabled) { checked -> ai.setProviderEnabledForSubapps("chatgpt", checked) }
            modelsRow.visibility = if (connected) View.VISIBLE else View.GONE
            modelsRow.isEnabled = !busy && connected
            modelsRow.alpha = if (enabled) 1f else 0.55f
            modelsSummary.text = modelsSummaryLabel(allowedCount)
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
            MaterialAlertDialogBuilder(uiContext)
                .setTitle("Reset saved ChatGPT sign-in?")
                .setMessage("This clears this app’s saved ChatGPT sign-in from this device. It does not revoke access at ChatGPT.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset credentials") { _, _ -> activity.lifecycleScope.launch {
                    ai.cancelProvider("chatgpt")
                    ai.inference.clearCatalog()
                    feedback = runCatching { ai.auth.resetLocalCredentials() }
                        .fold({ "Saved credentials removed. You can connect again." }, { it.message })
                    render()
                } }.show()
        }

        primary.setOnClickListener { signIn() }
        modelsRow.setOnClickListener {
            AiModelPickerSheet.show(activity, ai, "chatgpt", "ChatGPT", uiContext = uiContext) { render() }
        }
        more.setOnClickListener {
            val state = ai.auth.state.value
            val active = state.accounts.firstOrNull { it.clientId == state.activeClientId }
            PopupMenu(uiContext, more).apply {
                if (active?.canInfer == true) menu.add(0, 1, 0, "Check connection")
                if (active?.signedIn == true) menu.add(0, 2, 1, "Sign out")
                menu.add(0, 3, 2, "Reset saved sign-in")
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> checkConnection()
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
        render()
        return Service("chatgpt", "ChatGPT", dialog.findViewById(R.id.settings_group_chatgpt), {
            val state = ai.auth.state.value
            state.accounts.isNotEmpty() || state.phase != AuthPhase.IDLE || "chatgpt" in pending
        }, ::render) { signIn() }
    }

    private fun openGeminiEntry(
        activity: ComponentActivity,
        ai: SubappAiScope,
        uiContext: android.content.Context = activity,
        onSaved: (String) -> Unit,
        onClosed: () -> Unit
    ) {
        val editing = ai.geminiConnected
        val (input, field) = fieldLayout(uiContext, "Gemini API key", password = true)
        val form = keyEntryForm(activity, uiContext, input, "AI Studio", "https://aistudio.google.com/apikey", "Install a browser to open Google AI Studio.")
        showVerifyDialog(activity, uiContext = uiContext,
            title = if (editing) "Replace Gemini key" else "Add Gemini",
            message = "Paste a key from Google AI Studio. It is verified by listing models, without generating text, and stored encrypted on this device.",
            form = form,
            errorField = { input },
            verify = {
                val count = ai.saveGeminiKey(field.text?.toString().orEmpty())
                "Verified · $count models available."
            },
            onSaved = onSaved,
            onClosed = { field.text?.clear(); onClosed() })
    }

    private fun bindGemini(
        activity: ComponentActivity,
        ai: SubappAiScope,
        dialog: Dialog,
        onRemoved: (() -> Unit)? = null,
        uiContext: android.content.Context = activity
    ): Service {
        val status = dialog.findViewById<TextView>(R.id.settings_tv_gemini_status)
        val modelsRow = dialog.findViewById<View>(R.id.settings_row_gemini_models)
        val modelsSummary = dialog.findViewById<TextView>(R.id.settings_tv_gemini_models_summary)
        val enabledSwitch = dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_switch_gemini_enabled)
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_gemini_connection)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_gemini_more)
        var busy = false
        var feedback: String? = null
        fun render() {
            val allowedCount = ai.allowedModels("gemini")?.size
            val enabled = ai.geminiConnected && ai.isProviderEnabledForSubapps("gemini")
            enabledSwitch.visibility = if (ai.geminiConnected) View.VISIBLE else View.GONE
            enabledSwitch.isEnabled = !busy && ai.geminiConnected
            bindSwitchState(enabledSwitch, enabled) { checked -> ai.setProviderEnabledForSubapps("gemini", checked) }
            modelsRow.visibility = if (ai.geminiConnected) View.VISIBLE else View.GONE
            modelsRow.isEnabled = !busy && ai.geminiConnected
            modelsRow.alpha = if (enabled) 1f else 0.55f
            modelsSummary.text = modelsSummaryLabel(allowedCount)
            more.isEnabled = !busy && !ai.geminiRestoring
            connection.text = when {
                busy -> "Checking connection…"
                ai.geminiRestoring -> "Connecting…"
                ai.geminiConnected && enabled -> "Connected"
                ai.geminiConnected -> "Hidden from this app"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(uiContext,
                if (ai.geminiConnected && enabled && !busy) R.color.accent_green else R.color.on_surface_muted))
            status.text = feedback ?: when {
                ai.geminiRestoring -> "Restoring connection…"
                ai.geminiConnected -> ""
                else -> ai.geminiMessage.orEmpty()
            }
            status.visibility = if (status.text.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        fun runOperation(message: String, after: (() -> Unit)? = null, operation: suspend () -> String?) {
            busy = true; feedback = message; render()
            activity.lifecycleScope.launch {
                try {
                    feedback = operation()
                    after?.invoke()
                }
                catch (e: Exception) { feedback = e.message ?: "Gemini operation failed." }
                finally { busy = false; render() }
            }
        }
        fun openEntry() = openGeminiEntry(activity, ai, uiContext = uiContext, onSaved = { feedback = it; render() }, onClosed = {})
        modelsRow.setOnClickListener {
            AiModelPickerSheet.show(activity, ai, "gemini", "Gemini", uiContext = uiContext) { render() }
        }
        more.setOnClickListener {
            PopupMenu(uiContext, more).apply {
                if (ai.geminiConnected) menu.add(0, 0, 0, "Check connection")
                menu.add(0, 1, 1, "Replace key")
                menu.add(0, 2, 2, "Remove saved key")
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        0 -> runOperation("Checking connection…") { "Verified · ${ai.checkGemini()} models available." }
                        1 -> openEntry()
                        else -> MaterialAlertDialogBuilder(uiContext).setTitle("Remove saved Gemini key?")
                            .setMessage("Cancels unfinished Gemini requests. Completed results remain available for saving. The key is not revoked in Google AI Studio.")
                            .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                                runOperation("Removing key…", after = onRemoved) { ai.removeGeminiKey(); null }
                            }.show()
                    }
                    true
                }
                show()
            }
        }
        render()
        return Service("gemini", "Gemini", dialog.findViewById(R.id.settings_group_gemini),
            { ai.geminiConnected || ai.geminiRestoring || busy }, ::render) { openEntry() }
    }

    private fun openClaudeEntry(
        activity: ComponentActivity,
        ai: SubappAiScope,
        uiContext: android.content.Context = activity,
        onSaved: (String) -> Unit,
        onClosed: () -> Unit
    ) {
        val editing = ai.claudeConnected
        val (input, field) = fieldLayout(uiContext, "Claude API key", password = true)
        val form = keyEntryForm(activity, uiContext, input, "Claude Console", "https://platform.claude.com/settings/keys", "Install a browser to open the Claude Console.")
        showVerifyDialog(activity, uiContext = uiContext,
            title = if (editing) "Replace Claude key" else "Add Claude",
            message = "Paste a key from the Claude Console. It is verified by listing models, without generating text, and stored encrypted on this device.",
            form = form,
            errorField = { input },
            verify = {
                val count = ai.saveClaudeKey(field.text?.toString().orEmpty())
                "Verified · $count models available."
            },
            onSaved = onSaved,
            onClosed = { field.text?.clear(); onClosed() })
    }

    private fun bindClaude(
        activity: ComponentActivity,
        ai: SubappAiScope,
        dialog: Dialog,
        onRemoved: (() -> Unit)? = null,
        uiContext: android.content.Context = activity
    ): Service {
        val status = dialog.findViewById<TextView>(R.id.settings_tv_claude_status)
        val modelsRow = dialog.findViewById<View>(R.id.settings_row_claude_models)
        val modelsSummary = dialog.findViewById<TextView>(R.id.settings_tv_claude_models_summary)
        val enabledSwitch = dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_switch_claude_enabled)
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_claude_connection)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_claude_more)
        var busy = false
        var feedback: String? = null
        fun render() {
            val allowedCount = ai.allowedModels("claude")?.size
            val enabled = ai.claudeConnected && ai.isProviderEnabledForSubapps("claude")
            enabledSwitch.visibility = if (ai.claudeConnected) View.VISIBLE else View.GONE
            enabledSwitch.isEnabled = !busy && ai.claudeConnected
            bindSwitchState(enabledSwitch, enabled) { checked -> ai.setProviderEnabledForSubapps("claude", checked) }
            modelsRow.visibility = if (ai.claudeConnected) View.VISIBLE else View.GONE
            modelsRow.isEnabled = !busy && ai.claudeConnected
            modelsRow.alpha = if (enabled) 1f else 0.55f
            modelsSummary.text = modelsSummaryLabel(allowedCount)
            more.isEnabled = !busy && !ai.claudeRestoring
            connection.text = when {
                busy -> "Checking connection…"
                ai.claudeRestoring -> "Connecting…"
                ai.claudeConnected && enabled -> "Connected"
                ai.claudeConnected -> "Hidden from this app"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(uiContext,
                if (ai.claudeConnected && enabled && !busy) R.color.accent_green else R.color.on_surface_muted))
            status.text = feedback ?: when {
                ai.claudeRestoring -> "Restoring connection…"
                ai.claudeConnected -> ""
                else -> ai.claudeMessage.orEmpty()
            }
            status.visibility = if (status.text.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        fun runOperation(message: String, after: (() -> Unit)? = null, operation: suspend () -> String?) {
            busy = true; feedback = message; render()
            activity.lifecycleScope.launch {
                try {
                    feedback = operation()
                    after?.invoke()
                }
                catch (e: Exception) { feedback = e.message ?: "Claude operation failed." }
                finally { busy = false; render() }
            }
        }
        fun openEntry() = openClaudeEntry(activity, ai, uiContext = uiContext, onSaved = { feedback = it; render() }, onClosed = {})
        modelsRow.setOnClickListener {
            AiModelPickerSheet.show(activity, ai, "claude", "Claude", uiContext = uiContext) { render() }
        }
        more.setOnClickListener {
            PopupMenu(uiContext, more).apply {
                if (ai.claudeConnected) menu.add(0, 0, 0, "Check connection")
                menu.add(0, 1, 1, "Replace key")
                menu.add(0, 2, 2, "Remove saved key")
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        0 -> runOperation("Checking connection…") { "Verified · ${ai.checkClaude()} models available." }
                        1 -> openEntry()
                        else -> MaterialAlertDialogBuilder(uiContext).setTitle("Remove saved Claude key?")
                            .setMessage("Cancels unfinished Claude requests. Completed results remain available for saving. The key is not revoked in the Claude Console.")
                            .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                                runOperation("Removing key…", after = onRemoved) { ai.removeClaudeKey(); null }
                            }.show()
                    }
                    true
                }
                show()
            }
        }
        render()
        return Service("claude", "Claude", dialog.findViewById(R.id.settings_group_claude),
            { ai.claudeConnected || ai.claudeRestoring || busy }, ::render) { openEntry() }
    }

    private fun openCustomEntry(
        activity: ComponentActivity,
        ai: SubappAiScope,
        existing: CustomEndpoint?,
        uiContext: android.content.Context = activity,
        onSaved: (id: String, message: String) -> Unit,
        onClosed: () -> Unit
    ) {
        val editing = existing != null
        val (nameLayout, nameField) = fieldLayout(uiContext, "Name (optional), such as DFKI server", password = false)
        nameField.apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(existing?.alias.orEmpty())
            filters = arrayOf(android.text.InputFilter.LengthFilter(CustomEndpoint.MAX_ALIAS))
        }
        val (urlLayout, urlField) = fieldLayout(uiContext, "Base URL (https://…/v1, or http:// on a private network)", password = false)
        urlField.setText(existing?.baseUrl.orEmpty())
        val (keyLayout, keyField) = fieldLayout(uiContext, if (editing) "API key (leave empty to keep the current key)" else "API key", password = true)
        val form = android.widget.LinearLayout(uiContext).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val density = uiContext.resources.displayMetrics.density
            val pad = (20 * density).toInt()
            setPadding(pad, (8 * density).toInt(), pad, 0)
            addView(nameLayout)
            addView(urlLayout, ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * density).toInt() })
            addView(keyLayout, ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * density).toInt() })
        }
        var savedId: String? = existing?.providerId
        showVerifyDialog(activity, uiContext = uiContext,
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
                "Verified · $count models available."
            },
            onSaved = { msg -> savedId?.let { onSaved(it, msg) } },
            onClosed = { keyField.text?.clear(); onClosed() })
    }

    private fun bindCustomEndpoints(
        activity: ComponentActivity,
        ai: SubappAiScope,
        dialog: Dialog,
        onlyEndpointId: String? = null,
        onRemoved: (() -> Unit)? = null,
        uiContext: android.content.Context = activity
    ): Service {
        val container = dialog.findViewById<android.widget.LinearLayout>(R.id.settings_group_custom)
        val busyIds = mutableSetOf<String>()
        val feedbackById = mutableMapOf<String, String>()

        lateinit var render: () -> Unit

        fun openEntry(existing: CustomEndpoint? = null) {
            openCustomEntry(activity, ai, existing, uiContext = uiContext,
                onSaved = { id, msg -> feedbackById[id] = msg; render() },
                onClosed = {})
        }

        fun runOperation(endpointId: String, message: String, after: (() -> Unit)? = null, operation: suspend () -> String?) {
            busyIds += endpointId
            feedbackById[endpointId] = message
            render()
            activity.lifecycleScope.launch {
                try {
                    val result = operation()
                    if (result != null) feedbackById[endpointId] = result else feedbackById.remove(endpointId)
                    after?.invoke()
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
            val endpoints = if (onlyEndpointId != null) {
                ai.customEndpoints.filter { it.providerId == onlyEndpointId }
            } else {
                ai.customEndpoints
            }
            if (ai.customRestoring && endpoints.isEmpty()) {
                val row = android.view.LayoutInflater.from(uiContext).inflate(R.layout.item_settings_custom_endpoint, container, false)
                row.findViewById<TextView>(R.id.item_custom_title).text = CustomEndpoint.DEFAULT_NAME
                row.findViewById<TextView>(R.id.item_custom_connection).apply {
                    text = "Connecting…"
                    setTextColor(ContextCompat.getColor(uiContext, R.color.on_surface_muted))
                }
                row.findViewById<TextView>(R.id.item_custom_status).text = "Restoring connection…"
                row.findViewById<View>(R.id.item_custom_models).visibility = View.GONE
                row.findViewById<View>(R.id.item_custom_enabled).visibility = View.GONE
                row.findViewById<ImageButton>(R.id.item_custom_more).isEnabled = false
                container.addView(row)
            } else {
                for (endpoint in endpoints) {
                    val id = endpoint.providerId
                    val isBusy = id in busyIds
                    val enabled = ai.isProviderEnabledForSubapps(id)
                    val allowedCount = ai.allowedModels(id)?.size
                    val row = android.view.LayoutInflater.from(uiContext).inflate(R.layout.item_settings_custom_endpoint, container, false)
                    val title = row.findViewById<TextView>(R.id.item_custom_title)
                    val connection = row.findViewById<TextView>(R.id.item_custom_connection)
                    val status = row.findViewById<TextView>(R.id.item_custom_status)
                    val enabledSwitch = row.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.item_custom_enabled)
                    val modelsRow = row.findViewById<View>(R.id.item_custom_models)
                    val modelsSummary = row.findViewById<TextView>(R.id.item_custom_models_summary)
                    val more = row.findViewById<ImageButton>(R.id.item_custom_more)

                    title.text = endpoint.displayName
                    connection.text = when {
                        isBusy -> "Checking connection…"
                        enabled -> "Connected"
                        else -> "Hidden from this app"
                    }
                    connection.setTextColor(ContextCompat.getColor(uiContext,
                        if (!isBusy && enabled) R.color.accent_green else R.color.on_surface_muted))
                    status.text = listOfNotNull(endpoint.baseUrl, feedbackById[id]).joinToString("\n")
                    enabledSwitch.isEnabled = !isBusy
                    bindSwitchState(enabledSwitch, enabled) { checked -> ai.setProviderEnabledForSubapps(id, checked) }
                    modelsRow.isEnabled = !isBusy
                    modelsRow.alpha = if (enabled) 1f else 0.55f
                    modelsSummary.text = modelsSummaryLabel(allowedCount)
                    more.isEnabled = !isBusy && !ai.customRestoring

                    modelsRow.setOnClickListener {
                        AiModelPickerSheet.show(activity, ai, id, endpoint.displayName, uiContext = uiContext) { render() }
                    }
                    more.setOnClickListener {
                        PopupMenu(uiContext, more).apply {
                            menu.add(0, 0, 0, "Check connection")
                            menu.add(0, 1, 1, "Edit endpoint")
                            menu.add(0, 2, 2, "Remove custom endpoint")
                            setOnMenuItemClickListener { item ->
                                when (item.itemId) {
                                    0 -> runOperation(id, "Checking connection…") { "Verified · ${ai.checkCustomEndpoint(id)} models available." }
                                    1 -> openEntry(endpoint)
                                    else -> MaterialAlertDialogBuilder(uiContext).setTitle("Remove ${endpoint.displayName}?")
                                        .setMessage("Cancels unfinished requests to it. Completed results remain available for saving. The key is not revoked at the service.")
                                        .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                                            runOperation(id, "Removing…", after = onRemoved) { ai.removeCustomEndpoint(id); null }
                                        }.show()
                                }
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
            canAddMore = { ai.customEndpoints.size < CustomEndpoint.MAX_ENDPOINTS },
            start = { openEntry(null) }
        )
    }

    private fun openOpenRouterEntry(
        activity: ComponentActivity,
        ai: SubappAiScope,
        uiContext: android.content.Context = activity,
        onSaved: (String) -> Unit,
        onClosed: () -> Unit
    ) {
        val editing = ai.openRouterConnected
        val (input, field) = fieldLayout(uiContext, "OpenRouter API key", password = true)
        val form = keyEntryForm(activity, uiContext, input, "OpenRouter", "https://openrouter.ai/settings/keys", "Install a browser to open OpenRouter.")
        showVerifyDialog(activity, uiContext = uiContext,
            title = if (editing) "Replace OpenRouter key" else "Add OpenRouter",
            message = "Paste a key from your OpenRouter account. It is verified without generating text and stored encrypted on this device.",
            form = form,
            errorField = { input },
            verify = {
                ai.saveOpenRouterKey(field.text?.toString().orEmpty())
                "Key verified and saved."
            },
            onSaved = onSaved,
            onClosed = { field.text?.clear(); onClosed() })
    }

    private fun bindOpenRouter(
        activity: ComponentActivity,
        ai: SubappAiScope,
        dialog: Dialog,
        onRemoved: (() -> Unit)? = null,
        uiContext: android.content.Context = activity
    ): Service {
        val status = dialog.findViewById<TextView>(R.id.settings_tv_openrouter_status)
        val modelsRow = dialog.findViewById<View>(R.id.settings_row_openrouter_models)
        val modelsSummary = dialog.findViewById<TextView>(R.id.settings_tv_openrouter_models_summary)
        val enabledSwitch = dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_switch_openrouter_enabled)
        val connection = dialog.findViewById<TextView>(R.id.settings_tv_openrouter_connection)
        val more = dialog.findViewById<ImageButton>(R.id.settings_btn_openrouter_more)
        val paid = dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_switch_openrouter_paid)
        var busy = false
        var feedback: String? = null
        fun render() {
            val allowedCount = ai.allowedModels("openrouter")?.size
            val enabled = ai.openRouterConnected && ai.isProviderEnabledForSubapps("openrouter")
            enabledSwitch.visibility = if (ai.openRouterConnected) View.VISIBLE else View.GONE
            enabledSwitch.isEnabled = !busy && ai.openRouterConnected
            bindSwitchState(enabledSwitch, enabled) { checked -> ai.setProviderEnabledForSubapps("openrouter", checked) }
            modelsRow.visibility = if (ai.openRouterConnected) View.VISIBLE else View.GONE
            modelsRow.isEnabled = !busy && ai.openRouterConnected
            modelsRow.alpha = if (enabled) 1f else 0.55f
            modelsSummary.text = modelsSummaryLabel(allowedCount)
            more.isEnabled = !busy && !ai.openRouterRestoring
            connection.text = when {
                busy -> "Checking connection…"
                ai.openRouterRestoring -> "Connecting…"
                ai.openRouterConnected && enabled -> "Connected"
                ai.openRouterConnected -> "Hidden from this app"
                else -> "Not connected"
            }
            connection.setTextColor(ContextCompat.getColor(uiContext,
                if (ai.openRouterConnected && enabled && !busy) R.color.accent_green else R.color.on_surface_muted))
            paid.isEnabled = !busy && !ai.openRouterRestoring
            status.text = feedback ?: when {
                ai.openRouterRestoring -> "Restoring connection…"
                ai.openRouterConnected -> ""
                else -> ai.openRouterMessage.orEmpty()
            }
            status.visibility = if (status.text.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        fun runOperation(message: String, after: (() -> Unit)? = null, operation: suspend () -> String?) {
            busy = true; feedback = message; render()
            activity.lifecycleScope.launch {
                try {
                    feedback = operation()
                    after?.invoke()
                }
                catch (e: Exception) { feedback = e.message ?: "OpenRouter operation failed." }
                finally { busy = false; render() }
            }
        }
        fun openEntry() = openOpenRouterEntry(activity, ai, uiContext = uiContext, onSaved = { feedback = it; render() }, onClosed = {})
        modelsRow.setOnClickListener {
            AiModelPickerSheet.show(activity, ai, "openrouter", "OpenRouter", uiContext = uiContext) { render() }
        }
        paid.isChecked = ai.allowPaidModels
        paid.setOnCheckedChangeListener { _, enabled ->
            ai.setAllowPaid(enabled)
            feedback = if (enabled) "Paid models enabled. Generation can spend OpenRouter credits." else "Only explicitly free models are available."
            render()
        }
        more.setOnClickListener {
            PopupMenu(uiContext, more).apply {
                if (ai.openRouterConnected) menu.add(0, 0, 0, "Check connection")
                menu.add(0, 1, 1, "Replace key")
                menu.add(0, 2, 2, "Remove saved key")
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        0 -> runOperation("Checking connection…") { ai.checkOpenRouter(); "Connection verified." }
                        1 -> openEntry()
                        else -> MaterialAlertDialogBuilder(uiContext).setTitle("Remove saved OpenRouter key?")
                            .setMessage("Cancels unfinished OpenRouter requests. Completed results remain available for saving. The key is not revoked at OpenRouter.")
                            .setNegativeButton("Cancel", null).setPositiveButton("Remove") { _, _ ->
                                runOperation("Removing key…", after = onRemoved) { ai.removeOpenRouterKey(); null }
                            }.show()
                    }
                    true
                }
                show()
            }
        }
        render()
        return Service("openrouter", "OpenRouter", dialog.findViewById(R.id.settings_group_openrouter),
            { ai.openRouterConnected || ai.openRouterRestoring || busy }, ::render) { openEntry() }
    }

    private fun fieldLayout(uiContext: android.content.Context, hint: String, password: Boolean = false): Pair<TextInputLayout, com.google.android.material.textfield.TextInputEditText> {
        val layout = android.view.LayoutInflater.from(uiContext).inflate(R.layout.item_settings_text_field, null) as TextInputLayout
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
        uiContext: android.content.Context,
        input: TextInputLayout,
        linkLabel: String,
        url: String,
        noBrowserMessage: String
    ): View {
        val density = uiContext.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val topPad = (8 * density).toInt()
        val helperRow = android.widget.LinearLayout(uiContext).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (44 * density).toInt()
            val prompt = TextView(uiContext).apply {
                text = "Need an API key?"
                textSize = 13f
                setTextColor(ContextCompat.getColor(uiContext, R.color.on_surface_muted))
            }
            val link = TextView(uiContext).apply {
                text = "$linkLabel ↗"
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(uiContext, R.color.primary))
                val hPad = (6 * density).toInt()
                val vPad = (8 * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                val outValue = android.util.TypedValue()
                if (uiContext.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)) {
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
        return android.widget.LinearLayout(uiContext).apply {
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
        uiContext: android.content.Context = activity,
        title: String,
        message: String,
        form: View,
        errorField: (Exception) -> TextInputLayout,
        verify: suspend () -> String,
        onSaved: (String) -> Unit,
        onClosed: () -> Unit
    ) {
        val entry = MaterialAlertDialogBuilder(uiContext).setTitle(title).setMessage(message).setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Verify & save", null).create()
        var job: Job? = null
        var lastError: TextInputLayout? = null
        entry.setOnDismissListener { job?.cancel(); onClosed() }
        entry.setOnShowListener {
            val density = uiContext.resources.displayMetrics.density
            val save = entry.getButton(AlertDialog.BUTTON_POSITIVE)
            (save as? MaterialButton)?.apply {
                backgroundTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(uiContext, R.color.primary))
                setTextColor(ContextCompat.getColor(uiContext, R.color.on_primary))
                cornerRadius = (24 * density).toInt()
                val hPad = (18 * density).toInt()
                setPadding(hPad, paddingTop, hPad, paddingBottom)
            }
            (entry.getButton(AlertDialog.BUTTON_NEGATIVE) as? MaterialButton)?.setTextColor(
                ContextCompat.getColor(uiContext, R.color.on_surface_muted)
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

    private fun modelsSummaryLabel(selectedCount: Int?): String = when (selectedCount) {
        null -> "All models"
        1 -> "1 model selected"
        else -> "$selectedCount models selected"
    }

    private fun bindSwitchState(
        toggle: com.google.android.material.materialswitch.MaterialSwitch,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ) {
        toggle.setOnCheckedChangeListener(null)
        if (toggle.isChecked != checked) toggle.isChecked = checked
        toggle.setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
    }

    /** Collapsible card shell: summary header, the list of added services and the "Add AI service" menu. */
    private fun bindShell(
        activity: ComponentActivity,
        ai: SubappAiScope,
        dialog: Dialog,
        services: List<Service>,
        pending: MutableSet<String>,
        openPicker: Boolean = false,
        uiContext: android.content.Context = activity
    ): () -> Unit {
        val header = dialog.findViewById<View>(R.id.settings_ai_header)
        val summary = dialog.findViewById<TextView>(R.id.settings_tv_ai_summary)
        val chevron = dialog.findViewById<ImageView>(R.id.settings_iv_ai_chevron)
        val body = dialog.findViewById<View>(R.id.settings_ai_body)
        val add = dialog.findViewById<MaterialButton>(R.id.settings_btn_ai_add)
        fun render() {
            val shown = services.filter { it.added() }
            services.forEach { it.group.visibility = if (it in shown) View.VISIBLE else View.GONE }
            add.visibility = if (services.any { it.canAddMore() }) View.VISIBLE else View.GONE
            add.text = "Add another service"
            // With nothing added there is nothing to expand: the header shows "+" and opens the Add menu.
            val open = expandedByApp[ai.appId] == true && shown.isNotEmpty()
            body.visibility = if (open) View.VISIBLE else View.GONE
            chevron.setImageResource(when {
                shown.isEmpty() -> R.drawable.ic_add
                open -> R.drawable.ic_arrow_up
                else -> R.drawable.ic_arrow_down
            })
            val connectedProviders = ai.registry.providers.filter { it.connected() }
            val connected = connectedProviders.map { it.name }
            val enabled = connectedProviders.filter { ai.isProviderEnabledForSubapps(it.id) }.map { it.name }
            val waiting = shown.filter { s ->
                if (s.id == "custom") !ai.customConnected
                else ai.registry.providers.none { it.id == s.id && it.connected() }
            }.map { it.name }
            val restoring = ai.openRouterRestoring || ai.geminiRestoring || ai.claudeRestoring || ai.customRestoring || ai.auth.state.value.phase == AuthPhase.RESTORING
            summary.text = when {
                restoring -> "Checking saved services…"
                shown.isEmpty() -> "No services added"
                connected.isEmpty() -> "${waiting.joinToString()} · not connected yet"
                enabled.isEmpty() -> "${connected.joinToString()} · hidden from this app"
                else -> "${enabled.joinToString()} · available to this app"
            } + if (connected.isNotEmpty() && waiting.isNotEmpty()) "\n${waiting.joinToString()} needs attention" else ""
            header.contentDescription = "AI services, ${summary.text}. " + when {
                shown.isEmpty() -> "Add a service"
                open -> "Collapse"
                else -> "Expand"
            }
        }
        fun showProviderPicker() {
            val content = android.view.LayoutInflater.from(uiContext).inflate(R.layout.dialog_list_content, null)
            val list = content.findViewById<android.widget.LinearLayout>(R.id.dialog_list)
            val picker = MaterialAlertDialogBuilder(uiContext)
                .setTitle(R.string.ai_choose_service)
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .create()
            for (service in services.filter { it.canAddMore() }) {
                val (icon, description) = when (service.id) {
                    "chatgpt" -> R.drawable.ic_chatgpt to R.string.ai_chatgpt_summary
                    "openrouter" -> R.drawable.ic_openrouter to R.string.ai_openrouter_summary
                    "gemini" -> R.drawable.ic_gemini to R.string.ai_gemini_summary
                    "claude" -> R.drawable.ic_api_key to R.string.ai_claude_summary
                    else -> R.drawable.ic_terminal to R.string.ai_custom_summary
                }
                val row = com.wynh.appapp.databinding.ItemAppBackupActionBinding.inflate(android.view.LayoutInflater.from(uiContext), list, true)
                row.backupActionIcon.setImageResource(icon)
                row.backupActionTitle.text = service.name
                row.backupActionSummary.setText(description)
                row.backupActionSummary.visibility = View.VISIBLE
                row.root.setOnClickListener {
                    picker.dismiss()
                    pending += service.id
                    expandedByApp[ai.appId] = true
                    render()
                    service.start()
                }
            }
            picker.show()
        }
        header.setOnClickListener {
            if (services.none { it.added() }) showProviderPicker()
            else { expandedByApp[ai.appId] = !(expandedByApp[ai.appId] == true); render() }
        }
        add.setOnClickListener { showProviderPicker() }
        if (openPicker && services.none { it.added() }) showProviderPicker()
        return ::render
    }
}
