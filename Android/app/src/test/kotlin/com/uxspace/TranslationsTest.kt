package com.uxspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps the two languages the same size.
 *
 * Adding a string means adding it twice, and the second time is the one that
 * gets forgotten. Nothing catches it: the build succeeds, the app runs, and a
 * German phone shows one English label in the middle of a German screen. Nobody
 * writing the code sees it, because their own screen is the language they wrote
 * in.
 *
 * So the two files are compared by name. A string that exists in one and not
 * the other fails here, at the moment it is introduced, with the name printed.
 */
class TranslationsTest {

    @Test
    fun `every string exists in both languages`() {
        val english = names(BASE)
        val german = names(GERMAN)

        val untranslated = english - german
        val orphaned = german - english

        assertTrue(
            "no German translation for: ${untranslated.sorted()}",
            untranslated.isEmpty(),
        )
        assertTrue(
            "German strings with nothing to translate: ${orphaned.sorted()}",
            orphaned.isEmpty(),
        )
        assertEquals(english.size, german.size)
    }

    @Test
    fun `the string files are where this test thinks they are`() {
        // Without this, a moved resource directory turns the test above into a
        // comparison of two empty sets, which passes.
        assertTrue("not found: $BASE", file(BASE).isFile)
        assertTrue("not found: $GERMAN", file(GERMAN).isFile)
        assertTrue("suspiciously few strings", names(BASE).size > 40)
    }

    private fun names(path: String): Set<String> =
        NAME.findAll(file(path).readText()).map { it.groupValues[1] }.toSet()

    private fun file(path: String): File =
        listOf(File(path), File("app/$path")).firstOrNull { it.isFile } ?: File(path)

    private companion object {
        const val BASE = "src/main/res/values/strings.xml"
        const val GERMAN = "src/main/res/values-de/strings.xml"
        val NAME = Regex("""<string\s+name="([^"]+)"""")
    }
}
