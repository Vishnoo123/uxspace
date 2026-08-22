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
     * write.
     *
     * The shape is a much weaker signal than it looks, and used to be trusted
     * too far. It reads a frame as though it were equirectangular — 2:1 for one
     * eye — so anything narrower looked stacked and anything wider looked
     * side-by-side. A four-by-three film came out as over-under 3D. So the
     * shape is only consulted where the frame is one that an ordinary picture
     * does not take: much taller than it is wide, or much wider than any
     * cinema format.
     */
    fun packingFor(name: String, width: Int, height: Int): Int {
        val lower = name.lowercase()
        if (OVER_UNDER_MARKERS.any(lower::contains)) return NativeGlasses.PANO_OVER_UNDER
        if (SIDE_BY_SIDE_MARKERS.any(lower::contains)) return NativeGlasses.PANO_SIDE_BY_SIDE
        if (width <= 0 || height <= 0) return NativeGlasses.PANO_MONO
        val aspect = width.toFloat() / height
        return when {
            // Taller than square: nothing is shot that way, but stacking two
            // pictures is.
            aspect < TALLER_THAN_ANY_PICTURE -> NativeGlasses.PANO_OVER_UNDER
            // Wider than the widest cinema format, which is about 2.76:1.
            aspect > WIDER_THAN_ANY_PICTURE -> NativeGlasses.PANO_SIDE_BY_SIDE
            else -> NativeGlasses.PANO_MONO
        }
    }

    /**
     * How much world the picture covers: a screen, a hemisphere or a sphere.
     *
     * The default is a screen, and that is the important part. Most video is an
     * ordinary picture, and playing one on a sphere smears a single frame across
     * the whole world — the mistake this used to make for every film. So a
     * panorama has to be *shown*, not merely not ruled out.
     *
     * Two things show it. A name that says so, which is what cameras and
     * exporters write. Or a frame whose shape is characteristic: an
     * equirectangular image covers 360° across and 180° down, so one eye's worth
     * of a full sphere is 2:1 almost exactly, and one eye's worth of a
     * hemisphere is square. Ordinary films cluster at 1.78 and 2.39 and land on
     * neither.
     *
     * The square case additionally requires a stereo packing, because a
     * monoscopic VR180 is not a thing anyone shoots — two forward-facing lenses
     * are the whole point — whereas a square flat video is merely unusual.
     *
     * The frame must be divided by its [packing] before its shape means
     * anything, which is why this takes the packing rather than deriving it.
     */
    fun projectionFor(name: String, packing: Int, width: Int, height: Int): Int {
        val lower = name.lowercase()
        if (VR180_MARKERS.any(lower::contains)) return NativeGlasses.PANO_EQUIRECT_180
        if (PANORAMA_MARKERS.any(lower::contains)) return NativeGlasses.PANO_EQUIRECT_360
        if (width <= 0 || height <= 0) return NativeGlasses.PANO_FLAT

        val eyeAspect = when (packing) {
            NativeGlasses.PANO_OVER_UNDER -> width.toFloat() / (height / 2f)
            NativeGlasses.PANO_SIDE_BY_SIDE -> (width / 2f) / height
            else -> width.toFloat() / height
        }
        return when {
            kotlin.math.abs(eyeAspect - 2f) < EQUIRECT_TOLERANCE ->
                NativeGlasses.PANO_EQUIRECT_360
            packing != NativeGlasses.PANO_MONO &&
                kotlin.math.abs(eyeAspect - 1f) < EQUIRECT_TOLERANCE ->
                NativeGlasses.PANO_EQUIRECT_180
            else -> NativeGlasses.PANO_FLAT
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

    /**
     * How close an eye's aspect must be to 2:1 or 1:1 before it is taken as
     * evidence of a panorama. Tight, because ordinary films sit at 1.78 and
     * 2.39 and a loose bound would sweep them onto a sphere.
     */
    private const val EQUIRECT_TOLERANCE = 0.06f

    /** No camera shoots taller than square; stacking two pictures does. */
    private const val TALLER_THAN_ANY_PICTURE = 1.0f

    /** Wider than Ultra Panavision, the widest format anyone shoots. */
    private const val WIDER_THAN_ANY_PICTURE = 2.9f

    private val PANORAMA_MARKERS =
        listOf("360", "equirect", "spherical", "_vr.", "-vr.", "insta360", "theta")

    private val OVER_UNDER_MARKERS =
        listOf("_tb", "-tb", "_ou", "-ou", "overunder", "over-under", "topbottom", "top-bottom", "3dv")

    private val SIDE_BY_SIDE_MARKERS =
        listOf("_sbs", "-sbs", "_lr", "-lr", "sidebyside", "side-by-side", "3dh")

    private val VR180_MARKERS = listOf("vr180", "_180", "-180", "180x180", "half-sphere")
}
