package com.uxspace.glasses

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Holds the Kotlin constants to the Rust enums they stand for.
 *
 * These numbers cross a JNI boundary, and nothing checks them at either end. A
 * layout passed as 3 means anaglyph on one side and whatever 3 happens to be on
 * the other, and the failure is not a crash: the picture comes out plausible
 * and wrong. That is the expensive kind. An afternoon went into a stereo
 * disparity that measured the right size with the wrong sign, and the first
 * three hypotheses were all about which half of the texture an eye samples.
 *
 * So the discriminants are read out of the Rust source and compared. It is a
 * test that reads another language's source, which is unusual, and it is the
 * only thing that actually fails when someone renumbers an enum — the
 * alternative is a second copy of the numbers in a Kotlin test, which drifts in
 * exactly the same way as the first copy.
 */
class AbiConstantsTest {

    @Test
    fun `stereo layouts match the driver`() {
        val rust = discriminants("StereoLayout")
        assertEquals(rust["Mono"], NativeGlasses.PANO_MONO)
        assertEquals(rust["OverUnder"], NativeGlasses.PANO_OVER_UNDER)
        assertEquals(rust["SideBySide"], NativeGlasses.PANO_SIDE_BY_SIDE)
        assertEquals(rust["Anaglyph"], NativeGlasses.PANO_ANAGLYPH)
        assertEquals(rust["RowInterleaved"], NativeGlasses.PANO_ROW_INTERLEAVED)
    }

    @Test
    fun `anaglyph pairs match the driver`() {
        val rust = discriminants("AnaglyphPair")
        // Named for the eye that gets red, which is the left one — confirmed
        // against what ffmpeg's own anaglyph filters produce rather than
        // reasoned about, because both orders sound equally plausible written
        // down and only one of them is comfortable to wear.
        assertEquals(rust["RedCyan"], NativeGlasses.ANAGLYPH_RED_CYAN)
        assertEquals(rust["GreenMagenta"], NativeGlasses.ANAGLYPH_GREEN_MAGENTA)
        assertEquals(rust["YellowBlue"], NativeGlasses.ANAGLYPH_YELLOW_BLUE)
    }

    @Test
    fun `the driver source is where this test thinks it is`() {
        // Guards the guard. Every assertion above passes vacuously if the file
        // cannot be found and the parse returns nothing, which would make this
        // whole class a green tick that checks nothing.
        assertTrue("driver source not found at $DRIVER_SOURCE", source().isFile)
        assertTrue(discriminants("StereoLayout").size >= 5)
        assertTrue(discriminants("AnaglyphPair").size >= 3)
    }

    /**
     * Reads `Name = number` out of one `pub enum` block.
     *
     * Deliberately small: it looks for the enum by name, then takes explicit
     * discriminants until the closing brace. Rust enums whose values are
     * implicit would not be readable this way, which is a reason for the ones
     * crossing this boundary to keep writing them out.
     */
    private fun discriminants(enum: String): Map<String, Int> {
        val text = source().readText()
        val start = text.indexOf("pub enum $enum")
        if (start < 0) return emptyMap()
        val open = text.indexOf('{', start)
        val close = text.indexOf('}', open)
        if (open < 0 || close < 0) return emptyMap()
        return VARIANT.findAll(text.substring(open, close))
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
    }

    private fun source(): File {
        // The test runs with the module directory as its working directory
        // under Gradle, and from the repository root under some IDE runners.
        val candidates = listOf(File(DRIVER_SOURCE), File("glasses/$DRIVER_SOURCE"))
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    private companion object {
        const val DRIVER_SOURCE = "viture-v2/src/pano.rs"
        val VARIANT = Regex("""^\s*([A-Z][A-Za-z0-9]*)\s*=\s*(\d+)\s*,""", RegexOption.MULTILINE)
    }
}
