package com.wynh.chimera

import android.content.Context
import com.google.gson.JsonParser

data class ChimeraConfig(
    val appId: String,
    val subappUuid: String,
    val name: String,
    val version: String,
    val commit: String,
    val minimumHostLevel: Long,
    val aiProviders: List<String>,
    val orientation: String,
    val settingsEntry: String,
    val files: List<String>,
    /** When [commit] was made, in epoch seconds; null when the builder had no real commit. */
    val commitTime: Long? = null,
) {
    companion object {
        const val ASSET_PATH = "chimera-bundle.json"

        fun load(context: Context): ChimeraConfig =
            context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }

        fun parse(jsonText: String): ChimeraConfig {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val providers = root.getAsJsonArray("aiProviders")
                ?.mapNotNull { it.takeUnless { el -> el.isJsonNull }?.asString }
                .orEmpty()
                .ifEmpty { listOf("chatgpt", "openrouter", "gemini", "claude", "custom") }
            val files = root.getAsJsonArray("files")
                ?.mapNotNull { it.takeUnless { el -> el.isJsonNull }?.asString }
                .orEmpty()
            return ChimeraConfig(
                appId = root.get("appId").asString,
                subappUuid = root.get("subappUuid").asString,
                name = root.get("name").asString,
                version = root.get("version").asString,
                commit = root.get("commit").asString,
                minimumHostLevel = root.get("minimumHostLevel")?.asLong ?: 1L,
                aiProviders = providers,
                orientation = root.get("orientation")?.asString ?: "any",
                // `menu` and `button` were the host's gear button; the page now draws its own settings.
                settingsEntry = if (root.get("settingsEntry")?.asString == "none") "none" else "integrated",
                files = files,
                commitTime = root.get("commitTime")?.asLong,
            )
        }
    }
}
