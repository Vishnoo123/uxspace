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
    /** [NativeGlasses.PANO_EQUIRECT_360] or `PANO_EQUIRECT_180`. */
    val projection: Int = NativeGlasses.PANO_EQUIRECT_360,
    /** [NativeGlasses.PANO_MONO], `PANO_OVER_UNDER` or `PANO_SIDE_BY_SIDE`. */
    val packing: Int = NativeGlasses.PANO_MONO,
    val verdict: Verdict = Verdict.GUESSED,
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
}
