package com.uxspace.spatial.media

import com.uxspace.glasses.NativeGlasses

/**
 * How a file maps onto geometry, and how confidently that is known.
 *
 * Two independent things: the **projection** — how much world the image covers
 * and in what shape — and the **packing** — where in the frame each eye's image
 * sits. A file can be a full sphere in 2D, a hemisphere in 3D, or any other
 * combination, and neither answer implies the other.
 *
 * Immutable. Correcting one produces a new value with a stronger [verdict]; it
 * never mutates in place, so a guess and the correction that replaced it can
 * both be held at once.
 */
data class SpatialFormat(
    /**
     * [NativeGlasses.PANO_EQUIRECT_360], `PANO_EQUIRECT_180`, `PANO_FLAT` or
     * `PANO_CUBEMAP`.
     */
    val projection: Int = NativeGlasses.PANO_EQUIRECT_360,
    /**
     * [NativeGlasses.PANO_MONO], `PANO_OVER_UNDER`, `PANO_SIDE_BY_SIDE`,
     * `PANO_ANAGLYPH` or `PANO_ROW_INTERLEAVED`.
     */
    val packing: Int = NativeGlasses.PANO_MONO,
    val verdict: Verdict = Verdict.GUESSED,
    /**
     * Whether the eyes are the other way round from what the packing usually
     * means — the `right_left`, `bottom_top` and `_rl` variants.
     *
     * A swap rather than a packing of its own, because that is what it is: the
     * frame is split identically and only the labels differ.
     */
    val swapEyes: Boolean = false,
    /**
     * For [NativeGlasses.PANO_ANAGLYPH], which pair of complementary colours
     * the frame was encoded for.
     */
    val anaglyphPair: Int = NativeGlasses.ANAGLYPH_RED_CYAN,
) {

    /**
     * Where the answer came from. Ordered weakest to strongest, which is what
     * decides who wins when several sources disagree.
     */
    enum class Verdict {
        /** Inferred from the file name and the shape of the frame. */
        GUESSED,

        /** Read from a catalogue that scanned the file. */
        CATALOGUED,

        /** Read from the file's own metadata — its `st3d` box. */
        DECLARED,

        /** Chosen by the person looking at the result, who can see it. */
        CHOSEN,
    }

    /**
     * The stronger of two readings of the same file.
     *
     * Ties go to the incoming one, so re-reading a file's own metadata after a
     * catalogue said the same thing is not treated as a conflict.
     */
    fun mergedWith(other: SpatialFormat): SpatialFormat =
        if (other.verdict >= verdict) other else this

    companion object {
        /**
         * Unpacks the word the driver writes for one entry of a listing.
         *
         * The field layout is the driver's; it is stated here because a reader
         * of this file would otherwise have to go and find it, and it is fixed
         * by a test on both sides.
         */
        fun fromPacked(word: Int): SpatialFormat = SpatialFormat(
            packing = word and 0x7,
            projection = (word shr 3) and 0x7,
            swapEyes = (word shr 6) and 1 == 1,
            anaglyphPair = (word shr 7) and 0x3,
            verdict = when ((word shr 9) and 0x3) {
                1 -> Verdict.CATALOGUED
                2 -> Verdict.DECLARED
                3 -> Verdict.CHOSEN
                else -> Verdict.GUESSED
            },
        )
    }
}
