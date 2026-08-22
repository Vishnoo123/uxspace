package com.uxspace.spatial.media

import com.uxspace.glasses.NativeGlasses

/**
 * Working out how a file maps onto geometry, from whatever is known about it.
 *
 * Deliberately free of Android types so it runs in a plain JVM test. It is also
 * the part most likely to be wrong in a way nobody notices until the glasses are
 * on, which is the other reason it is kept testable.
 *
 * Nothing here is authoritative. A catalogue that scanned the file, or the
 * file's own `st3d` box, beats all of it — see [SpatialFormat.Verdict].
 */
object FormatInference {

    /**
     * Where each eye's image sits in the frame, from the file name first and the
     * shape of the frame second.
     *
     * The name comes first because it is the only place anyone ever *states* the
     * answer: `_TB`, `_SBS` and their variants are what cameras and editors
     * write. The frame shape is a fallback, and a good one, because an
     * equirectangular image has a known aspect and stacking two of them changes
     * it predictably.
     */
    fun packingFor(name: String, width: Int, height: Int): Int {
        val lower = name.lowercase()
        if (OVER_UNDER_MARKERS.any(lower::contains)) return NativeGlasses.PANO_OVER_UNDER
        if (SIDE_BY_SIDE_MARKERS.any(lower::contains)) return NativeGlasses.PANO_SIDE_BY_SIDE
        if (width <= 0 || height <= 0) return NativeGlasses.PANO_MONO
        val aspect = width.toFloat() / height
        return when {
            aspect < 1.5f -> NativeGlasses.PANO_OVER_UNDER
            aspect > 3.0f -> NativeGlasses.PANO_SIDE_BY_SIDE
            else -> NativeGlasses.PANO_MONO
        }
    }

    /**
     * Whether the footage covers the whole sphere or only the front hemisphere.
     *
     * The frame shape settles this only sometimes: over-under VR180 is 1:2 where
     * over-under 360 is 1:1, but side-by-side VR180 and monoscopic 360 are both
     * 2:1 and indistinguishable. So the name comes first, and the full sphere is
     * the fallback — commoner, and the kinder mistake, since half the footage is
     * still in front of you.
     *
     * The frame must be divided by its [packing] before its shape means
     * anything, which is why this takes the packing rather than deriving it.
     */
    fun projectionFor(name: String, packing: Int, width: Int, height: Int): Int {
        val lower = name.lowercase()
        if (VR180_MARKERS.any(lower::contains)) return NativeGlasses.PANO_EQUIRECT_180
        if (width <= 0 || height <= 0) return NativeGlasses.PANO_EQUIRECT_360
        val eyeAspect = when (packing) {
            NativeGlasses.PANO_OVER_UNDER -> width.toFloat() / (height / 2f)
            NativeGlasses.PANO_SIDE_BY_SIDE -> (width / 2f) / height
            else -> width.toFloat() / height
        }
        // One eye of a full sphere is 2:1; one eye of a hemisphere is square.
        return if (eyeAspect < 1.5f) {
            NativeGlasses.PANO_EQUIRECT_180
        } else {
            NativeGlasses.PANO_EQUIRECT_360
        }
    }

    /** Both, as a guess. */
    fun guess(name: String, width: Int, height: Int): SpatialFormat {
        val packing = packingFor(name, width, height)
        return SpatialFormat(
            projection = projectionFor(name, packing, width, height),
            packing = packing,
            verdict = SpatialFormat.Verdict.GUESSED,
        )
    }

    /**
     * Maps the stereo mode a catalogue reports onto a packing, or null when the
     * catalogue has told us nothing usable.
     *
     * The vocabulary is Kodi's, which is also Matroska's. Two cases return null
     * for quite different reasons, and both matter.
     *
     * An **absent or empty** mode is not a finding. A scanner writes the same
     * empty string whether it looked and saw a flat file or never looked at all,
     * so reading it as "monoscopic" would let an absence override a filename
     * somebody deliberately marked `_TB` — breaking exactly the files whose
     * owners took care. An explicit `mono` is different: that is a reading, and
     * it counts.
     *
     * The **interleaved and anaglyph** modes are real and are not two halves of
     * a frame; nothing here can split them, so inference takes over and the file
     * plays flat rather than wrongly.
     */
    fun packingForStereoMode(mode: String?): Int? = when (mode?.lowercase()?.trim()) {
        null, "" -> null
        "mono" -> NativeGlasses.PANO_MONO
        "top_bottom", "tb", "over_under" -> NativeGlasses.PANO_OVER_UNDER
        "left_right", "lr", "sbs", "side_by_side" -> NativeGlasses.PANO_SIDE_BY_SIDE
        else -> null
    }

    private val OVER_UNDER_MARKERS =
        listOf("_tb", "-tb", "_ou", "-ou", "overunder", "over-under", "topbottom", "top-bottom", "3dv")

    private val SIDE_BY_SIDE_MARKERS =
        listOf("_sbs", "-sbs", "_lr", "-lr", "sidebyside", "side-by-side", "3dh")

    private val VR180_MARKERS = listOf("vr180", "_180", "-180", "180x180", "half-sphere")
}
