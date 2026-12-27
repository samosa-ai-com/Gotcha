package com.gotcha

import com.gotcha.testsupport.RepoPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Legal page, the first-launch consent dialog and the Samosa sign-in load
 * their documents by asset path, and a missing asset only shows up at runtime as a "Failed to
 * read asset" line in place of the text. These checks read the screens'
 * sources, so a renamed or dropped document fails here instead.
 */
class LegalAssetsTest {

    private val screens = listOf(
        "com/gotcha/ui/LegalScreen.kt",
        "com/gotcha/LegalConsentDialog.kt",
        "com/gotcha/ui/SettingsCommon.kt"
    )

    private fun legalPaths(source: String): List<String> =
        Regex("\"(legal/[A-Za-z0-9-]+\\.md)\"").findAll(source).map { it.groupValues[1] }.toList()

    @Test
    fun `every legal document a screen loads is bundled and not empty`() {
        for (screen in screens) {
            val paths = legalPaths(RepoPaths.mainSource(screen))
            assertTrue("$screen loads no legal documents", paths.isNotEmpty())
            for (path in paths) {
                val asset = RepoPaths.file("app/src/main/assets/$path")
                assertTrue("$screen loads $path, which is not bundled", asset.isFile)
                assertTrue("$path is empty", asset.readText().isNotBlank())
            }
        }
    }

    @Test
    fun `the Samosa AIR terms are shown at sign-in and on the Legal page, not at first launch`() {
        val airTerms = "legal/samosa-air-terms.md"
        val shownOn = screens.filter { airTerms in legalPaths(RepoPaths.mainSource(it)) }

        // They bind only people who sign in, so nobody else is asked to accept them.
        assertEquals(listOf("com/gotcha/ui/LegalScreen.kt", "com/gotcha/ui/SettingsCommon.kt"), shownOn)
    }

    @Test
    fun `the Terms license the App under the AGPL and forbid nothing it allows`() {
        val terms = RepoPaths.file("app/src/main/assets/legal/terms.md").readText()
        val license = terms.substringAfter("\n3. LICENSE\n").substringBefore("\n4. ")

        assertTrue(license.contains(Regex("GNU Affero General\\s+Public License, version 3")))
        for (forbidden in listOf("may not", "reverse", "non-transferable", "revocable")) {
            assertFalse("Section 3 still says \"$forbidden\"", license.contains(forbidden))
        }
    }
}
