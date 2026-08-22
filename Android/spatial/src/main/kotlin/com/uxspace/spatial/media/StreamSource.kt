package com.uxspace.spatial.media

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.uxspace.glasses.NativeGlasses

/**
 * A video stream given as a URL, worked out well enough to play properly.
 *
 * The job is narrow and worth stating: somebody has a link, and it should come
 * up on the glasses at the best the panel and the link between them can manage,
 * with the geometry right. Everything hard about that is decided before the
 * first frame — which container it is, which of several offered qualities to
 * take, and whether the picture is a flat rectangle, a sphere or a pair of eyes.
 *
 * ## What decides the quality
 *
 * Adaptive streams offer a ladder of renditions and the player picks one. Left
 * alone it picks for a phone: a screen four inches across, held at arm's
 * length, where 1080p is generous. These glasses are a 1920x1080 panel *per
 * eye* filling fifty degrees, and a side-by-side 3D stream needs 3840 across to
 * give each eye a full picture. Asking for the phone's idea of enough is how a
 * 4K source ends up playing at 720p on a screen the size of a wall.
 *
 * So the ceiling is set from the panel rather than the phone, and the floor is
 * set high enough that the player does not drop to a rendition the glasses will
 * magnify into mush at the first sign of a slow second.
 *
 * ## What is deliberately not here
 *
 * Nothing that circumvents content protection. Where a stream is protected,
 * Android's own DRM stack handles it under licence — see [drmConfiguration] —
 * which is the arrangement that actually works with the services that use it.
 */
object StreamSource {

    /**
     * What one eye of the glasses is, in pixels.
     *
     * The quality ceiling is expressed against this rather than against the
     * phone's display, which is the whole point: the phone is a control panel
     * in somebody's pocket and its resolution has nothing to do with what is
     * being watched.
     */
    const val EYE_WIDTH = 1920
    const val EYE_HEIGHT = 1080

    /**
     * How a URL should be opened.
     *
     * [mimeType] is a hint to the player about the container, worked out from
     * the URL when the server has not said. Getting it wrong is not fatal —
     * media3 sniffs — but getting it right saves a round trip and, for a
     * manifest served without a useful content type, is the difference between
     * playing and not.
     */
    data class Request(
        val url: String,
        val label: String,
        val mimeType: String?,
        val format: SpatialFormat,
        val headers: Map<String, String> = emptyMap(),
    )

    /**
     * Reads a URL into something playable, with the geometry guessed from
     * whatever the URL says about itself.
     *
     * The guess is exactly as weak as guessing from a filename, and is marked
     * [SpatialFormat.Verdict.GUESSED] accordingly — a manifest may state the
     * truth in its own metadata, and the file's `st3d` and `sv3d` boxes beat
     * both once a track is open. This is the answer to have while waiting for a
     * better one.
     */
    fun of(url: String, label: String? = null): Request {
        val name = label ?: nameFromUrl(url)
        return Request(
            url = url,
            label = name,
            mimeType = mimeTypeFor(url),
            // The URL's own last path segment is all there is to go on, and
            // people do name these files `_sbs` and `360` — the same markers a
            // local file carries, for the same reason.
            format = FormatInference.guess(name, 0, 0),
        )
    }

    /**
     * The container a URL points at, or null to let the player sniff.
     *
     * Only the two that cannot be sniffed from the first bytes are worth
     * naming: a DASH manifest and an HLS playlist are both text, and a server
     * that serves them as `application/octet-stream` — which many do — leaves
     * the player guessing at XML.
     */
    fun mimeTypeFor(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".ism") || path.contains("/manifest") -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    /** The last path segment, which is the only name a URL offers. */
    fun nameFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        return path.substringAfterLast('/').ifEmpty { url }
    }

    /**
     * Builds the media item, including its DRM configuration where the stream
     * needs one.
     *
     * [licenceUrl] is the service's own licence server, which is what makes
     * protected content play: the player asks Android's `MediaDrm` for a
     * request, sends it there, and hands back the response. No key ever leaves
     * the secure path and none of it is this code's business — which is both
     * the legal arrangement and, as it happens, the only one that works on a
     * device with a hardware-backed keystore.
     */
    @UnstableApi
    fun mediaItem(request: Request, licenceUrl: String? = null): MediaItem {
        val builder = MediaItem.Builder().setUri(request.url)
        request.mimeType?.let(builder::setMimeType)
        if (licenceUrl != null) {
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(licenceUrl)
                    .setMultiSession(true)
                    .build(),
            )
        }
        return builder.build()
    }

    /**
     * The widest and tallest rendition worth taking, for a stream packed this
     * way.
     *
     * A side-by-side stream carries two eyes in one frame, so a full picture
     * per eye needs twice the width; an over-under or row-interleaved one needs
     * twice the height. Asking for one eye's worth would take a 1920-wide
     * rendition of a side-by-side stream and give each eye 960 — half the panel
     * — while a 3840-wide rendition sat unused on the server.
     */
    fun maximumVideoSize(packing: Int): Pair<Int, Int> = when (packing) {
        NativeGlasses.PANO_SIDE_BY_SIDE -> EYE_WIDTH * 2 to EYE_HEIGHT
        NativeGlasses.PANO_OVER_UNDER, NativeGlasses.PANO_ROW_INTERLEAVED ->
            EYE_WIDTH to EYE_HEIGHT * 2
        // Anaglyph carries both eyes in every pixel, so one eye's worth is the
        // whole frame.
        else -> EYE_WIDTH to EYE_HEIGHT
    }

    /**
     * The maximum for a panorama, which is a different question entirely.
     *
     * A sphere is not shown at its own resolution; a fraction of it is
     * magnified to fill the view. At the panel's 44 degrees across, roughly an
     * eighth of a 360 image is on screen at once — so a 4K sphere puts about
     * 480 pixels across the panel's 1920, and even 8K is only par. There is no
     * such thing as too much resolution here, and the ceiling exists only
     * because the decoder has one.
     */
    fun maximumPanoramaSize(): Pair<Int, Int> = MAX_DECODABLE_WIDTH to MAX_DECODABLE_HEIGHT

    /**
     * What the hardware decoder will take. 8K, which every recent Android
     * flagship decodes in HEVC and AV1 and which is the ceiling for 360
     * material anyone publishes.
     */
    private const val MAX_DECODABLE_WIDTH = 7680
    private const val MAX_DECODABLE_HEIGHT = 4320
}
