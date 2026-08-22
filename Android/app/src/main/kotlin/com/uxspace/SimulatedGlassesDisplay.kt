package com.uxspace

import android.graphics.Bitmap
import android.media.ImageReader
import android.graphics.PixelFormat
import android.util.Log
import com.uxspace.privileged.PrivilegedService
import java.io.File
import java.io.FileOutputStream

/**
 * A stand-in for the glasses' panel, for when the glasses are not attached.
 *
 * The driver can simulate the head; it cannot simulate a display, because
 * Android will only put a window on one that exists. So this makes one: a
 * virtual display the size the panel really is, created through the privileged
 * helper so it is trusted and can host the workspace exactly as the glasses do.
 *
 * ## Why bother, when the glasses exist
 *
 * They exist and they are one cable, one battery and one head. Everything this
 * project does above the panel — the workspace, the media library, the geometry
 * of a sphere — is worth being able to work on and, more to the point, *see*
 * when none of those three are available. And the phone underneath is real:
 * its sensors, its gyroscope, its volume keys, its scheduler and its GPU are
 * the ones that will run this, so a session here is a session on the target
 * hardware minus the panel.
 *
 * ## Why an ImageReader and not a plain surface
 *
 * Because the point is to look at it. `screencap` will not photograph a virtual
 * display, so the frames are taken from an [ImageReader] and can be written out
 * as a PNG — which is how the geometry gets checked at all without a pair of
 * glasses to put on. It is also the only way to check the two things that are
 * invisible from inside the renderer: whether the picture fills the panel, and
 * whether the two eyes differ where they should.
 */
class SimulatedGlassesDisplay private constructor(
    private val reader: ImageReader,
    val displayId: Int,
    val width: Int,
    val height: Int,
) {

    companion object {
        private const val TAG = "UxSpace/Simulated"

        /**
         * The name the stand-in carries.
         *
         * Deliberately not beginning with the `uxspace-` prefix that
         * [com.uxspace.glasses.GlassesDisplay] filters out — those are the
         * app's own per-window displays, and picking one of them as "the
         * glasses" once caused the workspace to be shown on top of itself.
         * This one is meant to be found.
         */
        const val NAME = "simulated-viture"

        /**
         * What the panel is in each of its modes, measured from the hardware.
         *
         * 2D is one 1920x1080 picture for both eyes; side-by-side is one
         * 3840x1080 frame split down the middle. See
         * `fixtures/measured_device.json` in the driver.
         */
        const val PANEL_WIDTH_2D = 1920
        const val PANEL_WIDTH_STEREO = 3840
        const val PANEL_HEIGHT = 1080

        /** Density the real panel reports: 25.4 dpi, which is 1 px per mm. */
        const val PANEL_DPI = 25

        @Volatile
        var current: SimulatedGlassesDisplay? = null
            private set

        /**
         * Creates the stand-in, or returns the existing one when it is already
         * the requested shape.
         *
         * Returns null when the privileged helper is not up, which is not an
         * error worth throwing over: without it there are no trusted displays
         * at all and the real glasses would not work either.
         */
        fun show(stereo: Boolean): SimulatedGlassesDisplay? {
            val width = if (stereo) PANEL_WIDTH_STEREO else PANEL_WIDTH_2D
            current?.let {
                if (it.width == width) return it
                // The panel changed shape, which on real glasses means it
                // re-advertised. Same here: the old display goes.
                it.release()
            }

            // Two frames of slack, so a renderer that produces one while the
            // last is still being read is not stalled by this.
            val reader = ImageReader.newInstance(width, PANEL_HEIGHT, PixelFormat.RGBA_8888, 2)
            val id = PrivilegedService.createVirtualDisplay(
                NAME, width, PANEL_HEIGHT, PANEL_DPI, reader.surface,
            )
            if (id == null) {
                Log.w(TAG, "no privileged helper — cannot stand in for the panel")
                reader.close()
                return null
            }
            Log.i(TAG, "standing in for the panel: id=$id ${width}x$PANEL_HEIGHT")
            return SimulatedGlassesDisplay(reader, id, width, PANEL_HEIGHT)
                .also { current = it }
        }

        /** Takes the stand-in away, as unplugging the glasses would. */
        fun hide() {
            current?.release()
        }
    }

    /**
     * Writes the newest frame to a PNG, and reports where it went.
     *
     * The whole reason for the ImageReader. Returns null when nothing has been
     * drawn yet, which is a real answer rather than a failure: a workspace that
     * has produced no frames is exactly what one wants to know about.
     */
    fun capture(into: File, requireDrawn: Boolean = true): File? {
        val image = reader.acquireLatestImage() ?: run {
            Log.w(TAG, "nothing has been drawn on the stand-in yet")
            return null
        }
        return try {
            val plane = image.planes[0]
            // Rows are padded to the plane's stride, so the bitmap is made at
            // the padded width and cropped. Reading it as if it were tightly
            // packed produces a picture that shears further with every row.
            val stridePixels = plane.rowStride / plane.pixelStride
            val padded = Bitmap.createBitmap(stridePixels, height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val exact = Bitmap.createBitmap(padded, 0, 0, width, height)
            padded.recycle()
            if (requireDrawn && isUniform(exact)) {
                // One flat colour across the whole panel. Almost always this is
                // a display that exists but has not been drawn on yet — the
                // workspace is a moment behind — and writing it out produces a
                // black PNG that is indistinguishable from a renderer that
                // failed. Say so instead, and let the caller wait.
                Log.i(TAG, "the stand-in is still blank")
                exact.recycle()
                return null
            }
            FileOutputStream(into).use { exact.compress(Bitmap.CompressFormat.PNG, 100, it) }
            exact.recycle()
            Log.i(TAG, "captured ${width}x$height to $into")
            into
        } catch (e: Exception) {
            Log.e(TAG, "could not capture the stand-in", e)
            null
        } finally {
            image.close()
        }
    }

    /**
     * Whether every pixel of a grid across the frame is the same colour.
     *
     * A sample rather than a scan: two million pixels compared is slower than
     * the frame it is checking, and a workspace that has drawn anything at all
     * will differ somewhere on a coarse grid. Wrong only for a scene that
     * genuinely is one flat colour everywhere, which is not a scene worth
     * photographing.
     */
    private fun isUniform(bitmap: Bitmap): Boolean {
        val first = bitmap.getPixel(0, 0)
        val steps = 16
        for (row in 0 until steps) {
            for (column in 0 until steps) {
                val x = column * (bitmap.width - 1) / (steps - 1)
                val y = row * (bitmap.height - 1) / (steps - 1)
                if (bitmap.getPixel(x, y) != first) return false
            }
        }
        return true
    }

    fun release() {
        PrivilegedService.releaseVirtualDisplay(displayId)
        reader.close()
        if (current === this) current = null
        Log.i(TAG, "stand-in released")
    }
}
