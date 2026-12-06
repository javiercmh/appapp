package com.wynh.appapp.updates

/** The part of a release's Markdown that the update sheet shows. */
object ReleaseNotes {
    /** [text] keeps `**bold**` markers; other inline Markdown is reduced to its text. */
    data class Line(val heading: Boolean, val text: String)

    /** Headings and paragraphs or list items, without the Installation section, which the app replaces. */
    fun parse(markdown: String): List<Line> {
        val lines = mutableListOf<Line>()
        var skipping = false
        for (raw in markdown.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
            val heading = Regex("#{1,6}\\s+(.*)").matchEntire(raw)?.groupValues?.get(1)
            if (heading != null) {
                skipping = heading.equals("Installation", ignoreCase = true)
                if (!skipping) lines += Line(true, inline(heading).replace("**", ""))
            } else if (!skipping) lines += Line(false, inline(raw.replace(Regex("^[-*+]\\s+"), "")))
        }
        // A heading with nothing under it says nothing.
        return lines.filterIndexed { index, line -> !line.heading || lines.getOrNull(index + 1)?.heading == false }
    }

    private fun inline(text: String) = text.replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1").replace("`", "")
}
