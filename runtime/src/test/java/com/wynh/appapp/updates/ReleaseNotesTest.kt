package com.wynh.appapp.updates

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

/** Publisher release notes (`app2Update.whatsNew`): what is read, and which versions the review shows. */
class ReleaseNotesTest {
    private fun manifest(version: String, whatsNew: String? = null) =
        """{"name":"Notes","version":"$version","app2Update":{"appId":"test.notes","minimumHostVersionCode":1,
            "github":{"owner":"o","repository":"r"},"managedFiles":["index.html","manifest.json"],"seedFiles":[]
            ${if (whatsNew != null) ""","whatsNew":$whatsNew""" else ""}}}"""
    private fun notes(json: String) = UpdatePackage.parse(manifest("1.0.0", json)).whatsNew

    @Test fun validNotesAreReadInOrder() {
        val pkg = UpdatePackage.parse(manifest("1.7.0", """{"1.7.0":["Use it in German"," Pick a variety "],"1.6.0":["Older"]}"""))
        assertEquals(listOf("Use it in German", "Pick a variety"), pkg.whatsNew["1.7.0"])
        assertEquals(listOf("Older"), pkg.whatsNew["1.6.0"])
        assertTrue(UpdatePackage.parse(manifest("1.0.0")).whatsNew.isEmpty())
    }

    @Test fun malformedNotesAreIgnoredWithoutFailingTheUpdate() {
        assertTrue(notes("""["1.0.0"]""").isEmpty())
        assertTrue(notes("\"text\"").isEmpty())
        assertTrue(notes("null").isEmpty())
        // Each broken version is dropped on its own; the valid ones stay.
        val mixed = notes("""{"1.0.0":["Fine"],"0.9.0":"not a list","0.8.0":[1],"0.7.0":[],"0.6.0":[""],"0.5.0":["Two\nlines"],"0.4.0":[["nested"]]}""")
        assertEquals(mapOf("1.0.0" to listOf("Fine")), mixed)
    }

    @Test fun oversizedNotesAreIgnored() {
        val tooMany = (1..21).joinToString(",") { "\"Line $it\"" }
        val tooLong = "\"${"x".repeat(501)}\""
        val longKey = "9".repeat(101)
        val parsed = notes("""{"1.0.0":[$tooMany],"0.9.0":[$tooLong],"$longKey":["Key too long"],"0.8.0":["${"y".repeat(250)}","${"z".repeat(250)}"]}""")
        assertEquals("only the version within every limit stays", setOf("0.8.0"), parsed.keys)
    }

    @Test fun detailsStoredBeforeNotesExistedReadAsNoNotes() {
        // Update details are stored with Gson; ones written by an older App² have no notes field.
        val stored = Gson().toJson(UpdatePackage.parse(manifest("1.0.0"))).replace(Regex(",?\"notes\":\\{[^}]*\\}"), "")
        assertTrue(Gson().fromJson(stored, UpdatePackage::class.java).whatsNew.isEmpty())
        val kept = Gson().fromJson(Gson().toJson(UpdatePackage.parse(manifest("1.0.0", """{"1.0.0":["Kept"]}"""))), UpdatePackage::class.java)
        assertEquals(listOf("Kept"), kept.whatsNew["1.0.0"])
    }

    private val history = mapOf(
        "1.7.0" to listOf("Seven"), "1.6.0" to listOf("Six a", "Six b"), "1.5.0" to listOf("Five"),
        "1.4.0" to listOf("Four"), "1.3.0" to listOf("Three"), "1.2.0" to listOf("Two"), "1.1.0" to listOf("One"),
    )

    @Test fun showsSkippedVersionsNewestFirstUnderTheirNumbers() {
        val lines = UpdateReviewCopy.releaseNotes(history, installed = "1.4.0", offered = "1.7.0")!!
        assertEquals(listOf("1.7.0", "• Seven", "1.6.0", "• Six a", "• Six b", "1.5.0", "• Five"), lines)
    }

    @Test fun preReleaseVersionsSortBetweenReleases() {
        val notes = mapOf("1.2.47" to listOf("Release"), "1.2.47-dev.3" to listOf("Dev"), "1.2.46" to listOf("Installed"))
        assertEquals(listOf("1.2.47", "• Release", "1.2.47-dev.3", "• Dev"), UpdateReviewCopy.releaseNotes(notes, "1.2.46", "1.2.47"))
        assertEquals("a pre-release offer stops below its release",
            listOf("1.2.47-dev.3", "• Dev"), UpdateReviewCopy.releaseNotes(notes, "1.2.46", "1.2.47-dev.3"))
    }

    @Test fun fallsBackWhenTheOfferedVersionHasNoNewNotes() {
        assertNull("no entry for the offered version", UpdateReviewCopy.releaseNotes(history, "1.6.0", "1.8.0"))
        assertNull("an older offered version", UpdateReviewCopy.releaseNotes(history, "1.7.0", "1.6.0"))
        assertNull("the same version, as a dev branch offers", UpdateReviewCopy.releaseNotes(history, "1.7.0", "1.7.0"))
        assertNull(UpdateReviewCopy.releaseNotes(emptyMap(), "1.0.0", "1.1.0"))
        assertEquals("without an installed version only the offered one is shown",
            listOf("1.7.0", "• Seven"), UpdateReviewCopy.releaseNotes(history, null, "1.7.0"))
    }

    @Test fun showsAtMostFiveVersionsThenCountsTheEarlierOnes() {
        val lines = UpdateReviewCopy.releaseNotes(history, "1.0.0", "1.7.0")!!
        assertEquals(listOf("1.7.0", "1.6.0", "1.5.0", "1.4.0", "1.3.0"), lines.filter { !it.startsWith("• ") && !it.startsWith("+ ") })
        assertEquals("+ 2 earlier versions", lines.last())
        assertEquals("+ 1 earlier version", UpdateReviewCopy.releaseNotes(history, "1.1.0", "1.7.0")!!.last())
    }

    @Test fun whatsNewPrefersNotesAndOtherwiseListsCommits() {
        val commits = Comparison("ahead", 1, 0, 1, listOf("Fix a typo"), emptyList())
        val withNotes = UpdatePackage.parse(manifest("1.1.0", """{"1.1.0":["Friendlier start screen"]}"""))
        assertEquals(listOf("1.1.0", "• Friendlier start screen"), UpdateReviewCopy.whatsNew(withNotes, "1.0.0", commits))
        val sameVersion = UpdatePackage.parse(manifest("1.0.0", """{"1.0.0":["Already installed"]}"""))
        assertEquals(listOf("• Fix a typo"), UpdateReviewCopy.whatsNew(sameVersion, "1.0.0", commits))
    }
}
