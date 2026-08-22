package com.uxspace.spatial

import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import com.uxspace.glasses.NativeGlasses

/**
 * Finds 360° videos to play and works out how each one is packed.
 *
 * Two sources: whatever videos are on the phone, and a couple of open clips to
 * try the player with before there is anything local.
 */
object PanoramaCatalogue {

    private const val TAG = "UxSpace/Panorama"

    /** The permission needed to see the phone's videos, by platform version. */
    val readPermission: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_VIDEO
        } else {
            @Suppress("DEPRECATION")
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun canReadLocalVideos(context: Context): Boolean =
        context.checkSelfPermission(readPermission) == PackageManager.PERMISSION_GRANTED

    /**
     * An open 360° clip, so the player can be tried before there is any local
     * material.
     *
     * Its packing is declared rather than guessed: the file's `st3d` box says
     * top-and-bottom, but its frame is 1920×1080, and 1.78:1 falls squarely in
     * the range [detectLayout] reads as monoscopic. Android exposes neither
     * `st3d` nor `sv3d` through `MediaExtractor`, so there is nothing to read it
     * from at runtime — hence the declaration here and the manual override in
     * the settings panel.
     */
    val demos: List<PanoramaLayer.Source> = listOf(
        PanoramaLayer.Source(
            uri = Uri.parse("https://storage.googleapis.com/exoplayer-test-media-1/360/congo.mp4"),
            layout = NativeGlasses.PANO_OVER_UNDER,
            label = "Demo · Congo (360° 3D)",
        ),
    )

    /**
     * Every video on the phone, newest first, each with its stereo layout worked
     * out. Returns an empty list when the read permission has not been granted —
     * the caller should offer [demos] regardless.
     *
     * Videos that are not panoramas are listed too. Telling them apart reliably
     * would mean parsing each file's spherical metadata, and the aspect-ratio
     * test below already misreads a flat 2:1 cinematic clip as equirectangular;
     * hiding files on that basis would lose real panoramas to the same error.
     * Playing an ordinary video on the sphere is merely odd, so the choice is
     * left to the viewer.
     */
    fun localVideos(context: Context, limit: Int = 60): List<PanoramaLayer.Source> {
        if (!canReadLocalVideos(context)) return emptyList()

        val columns = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
        )
        val out = mutableListOf<PanoramaLayer.Source>()
        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                columns,
                null,
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
                while (cursor.moveToNext() && out.size < limit) {
                    val name = cursor.getString(nameCol) ?: continue
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(idCol),
                    )
                    out += PanoramaLayer.Source(
                        uri = uri,
                        layout = detectLayout(name, cursor.getInt(widthCol), cursor.getInt(heightCol)),
                        label = name,
                    )
                }
            }
        } catch (e: SecurityException) {
            // The permission can be revoked between the check and the query.
            Log.w(TAG, "cannot read local videos", e)
        }
        return out
    }

    /**
     * Works out how a frame packs its eyes, from the filename first and the shape
     * of the frame second.
     *
     * There is no metadata channel that carries this, so the convention lives in
     * the filename — `_TB`, `_SBS` and their variants are what cameras and
     * editors write. Failing that, the aspect ratio is a good tell: an
     * equirectangular image covers 360° across and 180° down, so a monoscopic
     * frame is 2:1. Stacking two of them makes it 1:1; putting them side by side
     * makes it 4:1.
     */
    fun detectLayout(name: String, width: Int, height: Int): Int {
        val lower = name.lowercase()
        OVER_UNDER_MARKERS.firstOrNull { lower.contains(it) }?.let {
            return NativeGlasses.PANO_OVER_UNDER
        }
        SIDE_BY_SIDE_MARKERS.firstOrNull { lower.contains(it) }?.let {
            return NativeGlasses.PANO_SIDE_BY_SIDE
        }
        if (width <= 0 || height <= 0) return NativeGlasses.PANO_MONO
        val aspect = width.toFloat() / height
        return when {
            aspect < 1.5f -> NativeGlasses.PANO_OVER_UNDER
            aspect > 3.0f -> NativeGlasses.PANO_SIDE_BY_SIDE
            else -> NativeGlasses.PANO_MONO
        }
    }

    /**
     * Describes a video handed over from outside — a file manager, a gallery, a
     * share sheet — working out its name and frame packing where it can.
     *
     * A remote URL is taken at face value: fetching it twice to measure the frame
     * would double the traffic before playback even starts, and the decoder will
     * report the real size once it opens.
     */
    fun sourceFor(context: Context, uri: Uri): PanoramaLayer.Source {
        var name = uri.lastPathSegment ?: uri.toString()
        var width = 0
        var height = 0
        if (uri.scheme == "content") {
            val columns = arrayOf(
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
            )
            runCatching {
                context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        name = c.getString(0) ?: name
                        width = c.getInt(1)
                        height = c.getInt(2)
                    }
                }
            }.onFailure { Log.w(TAG, "cannot describe $uri", it) }
        }
        return PanoramaLayer.Source(uri, detectLayout(name, width, height), name)
    }

    /** Human-readable name for a layout constant. */
    fun layoutLabel(layout: Int): String = when (layout) {
        NativeGlasses.PANO_OVER_UNDER -> "3D over-under"
        NativeGlasses.PANO_SIDE_BY_SIDE -> "3D side-by-side"
        else -> "2D"
    }

    private val OVER_UNDER_MARKERS =
        listOf("_tb", "-tb", "_ou", "-ou", "overunder", "over-under", "topbottom", "top-bottom", "3dv")

    private val SIDE_BY_SIDE_MARKERS =
        listOf("_sbs", "-sbs", "_lr", "-lr", "sidebyside", "side-by-side", "3dh")
}
