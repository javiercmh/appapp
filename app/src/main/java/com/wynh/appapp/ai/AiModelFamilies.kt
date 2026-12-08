package com.wynh.appapp.ai

import com.wynh.appapp.ai.network.ModelChoice

/** Sorts a provider's models into families by name, for the model picker. */
object AiModelFamilies {
    const val LATEST = "Latest"
    const val OTHER = "Other"

    // A name, then a version that is not a parameter count such as "7b".
    private val versioned = Regex("^([a-z]+)[-_ ]?(\\d{1,2}(?:\\.\\d+)?)(?![\\d.]|b\\b)", RegexOption.IGNORE_CASE)

    /** Families in catalog order, with [OTHER] last. */
    fun group(models: List<ModelChoice>): Map<String, List<ModelChoice>> {
        val groups = models.groupBy(::familyOf)
        val other = groups[OTHER] ?: return groups
        return (groups - OTHER) + (OTHER to other)
    }

    fun familyOf(model: ModelChoice): String {
        val slug = model.slug.removePrefix("models/")
        // Aggregators such as OpenRouter use "vendor/model" and "Vendor: Model".
        if ('/' in slug) {
            val vendor = model.displayName.substringBefore(": ", "").trim()
            return vendor.ifEmpty { slug.substringBefore('/').titled() }.ifEmpty { OTHER }
        }
        versioned.find(slug)?.let { match ->
            val (name, version) = match.destructured
            return if (name.length == 1) name.lowercase() + version else "${name.titled()} $version"
        }
        return if (slug.endsWith("-latest", ignoreCase = true)) LATEST else OTHER
    }

    /** "gemini" to "Gemini", and vowelless acronyms such as "gpt" to "GPT". */
    private fun String.titled(): String =
        if (length <= 4 && none { it.lowercaseChar() in "aeiou" }) uppercase()
        else replaceFirstChar { it.uppercase() }
}
