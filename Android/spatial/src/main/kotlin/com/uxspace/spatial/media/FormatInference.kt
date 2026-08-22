package com.uxspace.spatial.media

import com.uxspace.glasses.NativeGlasses
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Working out how a file maps onto geometry, from whatever is known about it.
 *
 * Deliberately free of Android types so it runs in a plain JVM test. It is also
 * the part most likely to be wrong in a way nobody notices until the glasses are
 * on, which is the other reason it is kept testable.
 *
 * Nothing here is authoritative. A catalogue that scanned the file, or the
 * file's own `st3d` box, beats all of it — see [SpatialFormat.Verdict].
 *
 * ## Where the work actually happens
 *
 * [guessAll] hands a whole listing to the driver in one crossing and is what
 * runs on a device. Everything below it is the same reasoning written out in
 * Kotlin, kept for two reasons: it is what runs when the native library is not
 * loaded, and it is what the plain-JVM tests exercise. The two are pinned to
 * each other by `fixtures/spatial_formats.json`, which both sides read — a
 * disagreement fails a test rather than showing somebody a film inside-out.
 */
object FormatInference {

    /** One entry to read: what the catalogue said about one file. */
    data class Query(
        val name: String,
        val stereoMode: String? = null,
        val width: Int = 0,
        val height: Int = 0,
    )

    /**
     * Reads a whole listing at once.
     *
     * A browse answers with hundreds of entries and each needs the same three
     * questions answered. Done one at a time in Kotlin that is a case-folded
     * copy of every name, thirty substring searches over each, and — once the
     * driver is doing the work — a boundary crossing apiece. Done this way it
     * is one crossing, no allocation per entry, and a character-set filter that
     * throws out most of the searches before they start.
     *
     * Measured on the device: 0.23 ms for a five-hundred-entry folder.
     *
     * Falls back to the Kotlin reading, entry by entry, when the driver is not
     * there — which is what happens in a plain JVM test, and must give the same
     * answers.
     */
    fun guessAll(queries: List<Query>): List<SpatialFormat> {
        if (queries.isEmpty()) return emptyList()
        return nativeGuessAll(queries) ?: queries.map { guessOne(it) }
    }

    /** The driver's reading, or null if it is not available or refused. */
    private fun nativeGuessAll(queries: List<Query>): List<SpatialFormat>? = runCatching {
        val names = queries.map { it.name.toByteArray(Charsets.UTF_8) }
        val modes = queries.map { (it.stereoMode ?: "").toByteArray(Charsets.UTF_8) }
        val blobSize = names.sumOf { it.size } + modes.sumOf { it.size }

        val blob = direct(blobSize)
        val meta = direct(queries.size * NativeGlasses.LIBRARY_META_WORDS * Int.SIZE_BYTES)
        val out = direct(queries.size * Int.SIZE_BYTES)
        val metaWords = meta.asIntBuffer()

        var offset = 0
        for (i in queries.indices) {
            val nameOffset = offset
            blob.put(names[i]); offset += names[i].size
            val modeOffset = offset
            blob.put(modes[i]); offset += modes[i].size
            metaWords.put(nameOffset)
            metaWords.put(names[i].size)
            metaWords.put(modeOffset)
            metaWords.put(modes[i].size)
            metaWords.put(queries[i].width.coerceAtLeast(0))
            metaWords.put(queries[i].height.coerceAtLeast(0))
        }

        // A zero-length direct buffer has no address to hand over; a listing of
        // entries with no names at all is legal and reads as such.
        val written = NativeGlasses.libraryInfer(blob.takeIf { blobSize > 0 }, meta, out)
        if (written != queries.size) return@runCatching null
        val words = out.asIntBuffer()
        List(queries.size) { SpatialFormat.fromPacked(words.get(it)) }
    }.getOrNull()

    private fun direct(bytes: Int): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.coerceAtLeast(1)).order(ByteOrder.nativeOrder())

    /** One entry, the Kotlin way. The fallback, and what the JVM tests read. */
    private fun guessOne(query: Query): SpatialFormat {
        val declared = packingForStereoMode(query.stereoMode)
        val packing = declared?.packing
            ?: packingFor(query.name, query.width, query.height)
        return SpatialFormat(
            projection = projectionFor(query.name, packing, query.width, query.height),
            packing = packing,
            verdict = if (declared != null) {
                SpatialFormat.Verdict.CATALOGUED
            } else {
                SpatialFormat.Verdict.GUESSED
            },
            swapEyes = declared?.swapEyes ?: false,
            anaglyphPair = declared?.anaglyphPair ?: NativeGlasses.ANAGLYPH_RED_CYAN,
        )
    }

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
            // Interleaving halves the height per eye exactly as stacking does.
            NativeGlasses.PANO_OVER_UNDER, NativeGlasses.PANO_ROW_INTERLEAVED ->
                width.toFloat() / (height / 2f)
            NativeGlasses.PANO_SIDE_BY_SIDE -> (width / 2f) / height
            // An anaglyph frame is full size for both eyes; only colour is shared.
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
    fun guess(name: String, width: Int, height: Int): SpatialFormat =
        guessOne(Query(name, null, width, height))

    /** What a catalogue's stereo mode states, when it states anything. */
    data class Declared(
        val packing: Int,
        val swapEyes: Boolean = false,
        val anaglyphPair: Int = NativeGlasses.ANAGLYPH_RED_CYAN,
    )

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
     * **Checkerboard and column-interleaved** are real and are not handled: each
     * would need its own fragment path. They fall through to inference, which
     * plays the file flat rather than wrongly.
     *
     * The reversed variants come back as their forward counterpart with the eyes
     * swapped, because that is what they are: the frame is split identically and
     * only the labels differ.
     */
    fun packingForStereoMode(mode: String?): Declared? = when (mode?.lowercase()?.trim()) {
        null, "" -> null
        "mono" -> Declared(NativeGlasses.PANO_MONO)
        "top_bottom", "tb", "over_under" -> Declared(NativeGlasses.PANO_OVER_UNDER)
        "bottom_top" -> Declared(NativeGlasses.PANO_OVER_UNDER, swapEyes = true)
        "left_right", "lr", "sbs", "side_by_side" ->
            Declared(NativeGlasses.PANO_SIDE_BY_SIDE)
        "right_left", "rl" -> Declared(NativeGlasses.PANO_SIDE_BY_SIDE, swapEyes = true)
        "row_interleaved_lr" -> Declared(NativeGlasses.PANO_ROW_INTERLEAVED)
        "row_interleaved_rl" -> Declared(NativeGlasses.PANO_ROW_INTERLEAVED, swapEyes = true)
        // Matroska's label reads the other way round; see ANAGLYPH_RED_CYAN.
        "anaglyph_cyan_red" ->
            Declared(NativeGlasses.PANO_ANAGLYPH, anaglyphPair = NativeGlasses.ANAGLYPH_RED_CYAN)
        "anaglyph_green_magenta" ->
            Declared(
                NativeGlasses.PANO_ANAGLYPH,
                anaglyphPair = NativeGlasses.ANAGLYPH_GREEN_MAGENTA,
            )
        "anaglyph_yellow_blue" ->
            Declared(NativeGlasses.PANO_ANAGLYPH, anaglyphPair = NativeGlasses.ANAGLYPH_YELLOW_BLUE)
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
