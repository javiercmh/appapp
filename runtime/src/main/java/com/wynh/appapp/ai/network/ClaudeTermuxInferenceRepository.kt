package com.wynh.appapp.ai.network

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Uses the user-installed helper in Termux. App² handles only prompts and results. */
class ClaudeTermuxInferenceRepository(private val context: Context) : InferenceRepository {
    override suspend fun models(): List<ModelChoice> {
        requirePermission()
        return listOf(ModelChoice(MODEL, "Claude Sonnet 5.5"))
    }

    suspend fun verify() {
        run("check", "", 15_000)
    }

    override suspend fun check(model: String): String =
        generate(model, "Reply in plain text.", "Say exactly: Hello, AppApp!")

    override suspend fun generate(model: String, instructions: String, input: String, effort: String?): String {
        if (model != MODEL || effort != null)
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "Choose Claude Sonnet 5.5. This provider uses medium effort.")
        val prompt = if (instructions.isBlank()) input else "$instructions\n\n$input"
        // Android transports stdin as a UTF-16 string in a Binder transaction.
        if (prompt.length > 100_000)
            throw ApiFailure(ApiFailure.Kind.INVALID_REQUEST, "The combined instructions and prompt are too long for Termux.")
        return parseResponse(run("generate", prompt, 610_000))
    }

    private fun requirePermission() {
        if (ContextCompat.checkSelfPermission(context, PERMISSION) != PackageManager.PERMISSION_GRANTED)
            throw ApiFailure(ApiFailure.Kind.PERMISSION, "Install Termux and allow App² to run commands in Termux in Android’s app permissions.")
    }

    private suspend fun run(operation: String, stdin: String, timeoutMs: Long): String {
        requirePermission()
        val action = "${context.packageName}.CLAUDE_RESULT.${UUID.randomUUID()}"
        val answer = CompletableDeferred<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) answer.complete(intent)
            }
        }
        val callback = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT
        )
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val command = Intent("com.termux.RUN_COMMAND")
                .setClassName("com.termux", "com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH", "~/.local/bin/app2-claude")
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf(operation))
                .putExtra("com.termux.RUN_COMMAND_STDIN", stdin)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "App² · Claude Code")
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            val started = try {
                context.startService(command)
            } catch (_: IllegalStateException) {
                throw ApiFailure(ApiFailure.Kind.BACKGROUND_SERVICE, "Open App² and Termux on screen once, then try again.")
            } catch (_: SecurityException) {
                throw ApiFailure(ApiFailure.Kind.PERMISSION, "Android blocked App² from starting Termux. Check App²’s permissions.")
            }
            if (started == null) throw ApiFailure(ApiFailure.Kind.SERVICE, "Termux’s command service is unavailable.")
            val response = withTimeoutOrNull(timeoutMs) { answer.await() }
                ?: throw ApiFailure(ApiFailure.Kind.TIMEOUT, "Termux did not return a result. Check Termux and try again.")
            val result = response.getBundleExtra("result") ?: throw HttpGateway.malformed()
            // Termux uses Activity.RESULT_OK for its transport status and a separate process exit code.
            if (result.getInt("err") != Activity.RESULT_OK)
                throw ApiFailure(ApiFailure.Kind.SERVICE, "Termux could not run the App² helper. Check its installation and allow-external-apps setting.")
            when (result.getInt("exitCode", -1)) {
                0 -> Unit
                69 -> throw ApiFailure(ApiFailure.Kind.AUTHENTICATION, "Run claude auth login in Termux.")
                127 -> throw ApiFailure(ApiFailure.Kind.SERVICE, "Install the Claude Code launcher and util-linux in Termux.")
                75 -> throw ApiFailure(ApiFailure.Kind.REQUEST_IN_PROGRESS, "A Claude Code request is already running in Termux.")
                124, 137 -> throw ApiFailure(ApiFailure.Kind.TIMEOUT, "Claude Code exceeded the Termux request time limit.")
                else -> throw ApiFailure(ApiFailure.Kind.SERVICE, "Claude Code failed in Termux. Check its setup and account usage in Termux.")
            }
            val output = result.getString("stdout").orEmpty()
            val originalLength = result.getString("stdout_original_length")?.toIntOrNull()
            if (originalLength != null && originalLength > output.length)
                throw ApiFailure(ApiFailure.Kind.RESPONSE_TOO_LARGE, "Termux truncated the Claude Code reply.")
            return output
        } finally {
            callback.cancel()
            context.unregisterReceiver(receiver)
        }
    }

    companion object {
        const val ID = "claude-termux"
        const val LABEL = "Claude Code (Termux)"
        const val PERMISSION = "com.termux.permission.RUN_COMMAND"
        private const val MODEL = "claude-sonnet-5-5"

        internal fun parseResponse(json: String): String {
            val reply = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
                ?: throw HttpGateway.malformed()
            val type = reply.get("type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            val isError = reply.get("is_error")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
            if (type != "result" || isError == null) throw HttpGateway.malformed()
            if (isError) throw ApiFailure(ApiFailure.Kind.SERVICE, "Claude Code returned an error. Check its account and model in Termux.")
            val result = reply.get("result")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            return result?.takeIf(String::isNotBlank) ?: throw HttpGateway.malformed()
        }
    }
}
