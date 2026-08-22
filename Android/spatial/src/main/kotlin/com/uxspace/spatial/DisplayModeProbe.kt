package com.uxspace.spatial

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import com.uxspace.glasses.NativeGlasses

/**
 * Works out which display modes the glasses actually accept, by asking for each
 * in turn and looking at what Android ends up with.
 *
 * Two of the panel's mode numbers are known from watching the vendor SDK build
 * frames — `0x31` for 1920×1080 and `0x32` for the 3840×1080 side-by-side pair —
 * and both are 60 Hz. The numbering leaves obvious neighbours unexplored, and
 * the glasses are rated well above 60 Hz, so the mode that unlocks it is
 * probably one of them. Nothing documents which.
 *
 * There is no query for the supported set, so the only way to find out is to
 * ask and watch. That is intrusive by nature: a mode the panel cannot show
 * blanks it until something valid is sent. Two things make it safe enough to
 * run. The command travels over USB HID, which is a different link from the
 * video, so the glasses keep listening even with nothing on screen. And the
 * probe reverts to the mode it started from after every candidate, whether or
 * not that candidate worked — so the worst case is a few seconds of black,
 * not a pair of glasses that needs unplugging.
 *
 * Debug builds only. See `MainActivity`.
 */
object DisplayModeProbe {

    private const val TAG = "UxSpace/ModeProbe"

    /** Mode numbers to try, beyond the two already known. */
    private val CANDIDATES = intArrayOf(
        0x33, 0x34, 0x35,
        0x41, 0x42, 0x43, 0x44, 0x45,
    )

    /** Long enough for the video link to renegotiate and Android to re-enumerate. */
    private const val SETTLE_MS = 3500L

    /** What Android reported while a candidate was active. */
    data class Result(
        val mode: Int,
        val width: Int,
        val height: Int,
        val refreshHz: Float,
        val usable: Boolean,
    ) {
        override fun toString(): String = when {
            !usable -> "0x%02X  no display".format(mode)
            else -> "0x%02X  %dx%d @ %.0f Hz".format(mode, width, height, refreshHz)
        }
    }

    @Volatile
    var lastResults: List<Result> = emptyList()
        private set

    @Volatile
    var running: Boolean = false
        private set

    /**
     * Runs the sweep on a background thread and reports through [onDone].
     *
     * [safeMode] is what the panel is returned to between candidates and at the
     * end. Pass the mode it is in now, not a guess: reverting to a mode the
     * glasses were never in is how a probe turns into a support call.
     */
    fun run(
        context: Context,
        safeMode: Int = WorkspaceController.DISPLAY_MODE_2D,
        onDone: (List<Result>) -> Unit = {},
    ) {
        if (running) {
            Log.w(TAG, "already running")
            return
        }
        running = true
        Thread({
            val results = mutableListOf<Result>()
            try {
                for (mode in CANDIDATES) {
                    results += probe(context, mode)
                    restore(safeMode)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "probe failed", e)
            } finally {
                // Whatever happened above, the panel goes back to something that
                // shows a picture.
                restore(safeMode)
                lastResults = results
                running = false
                Log.i(TAG, "probe finished:\n${results.joinToString("\n") { "  $it" }}")
                onDone(results)
            }
        }, "uxspace-mode-probe").start()
    }

    private fun probe(context: Context, mode: Int): Result {
        Log.i(TAG, "trying 0x%02X".format(mode))
        if (NativeGlasses.setDisplayMode(mode) != 0) {
            Log.w(TAG, "0x%02X rejected by the device".format(mode))
            return Result(mode, 0, 0, 0f, usable = false)
        }
        Thread.sleep(SETTLE_MS)

        val display = glassesDisplay(context)
            ?: return Result(mode, 0, 0, 0f, usable = false)
        val active = display.mode
        return Result(
            mode = mode,
            width = active.physicalWidth,
            height = active.physicalHeight,
            refreshHz = active.refreshRate,
            usable = true,
        ).also { Log.i(TAG, "  -> $it") }
    }

    private fun restore(safeMode: Int) {
        NativeGlasses.setDisplayMode(safeMode)
        Thread.sleep(SETTLE_MS)
    }

    /**
     * The glasses' display, if Android currently has one. Matched by name rather
     * than by id, because the id changes every time the link renegotiates —
     * which is exactly what this probe keeps causing.
     */
    private fun glassesDisplay(context: Context): Display? {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return null
        return manager.displays.firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY &&
                it.name.contains("VITURE", ignoreCase = true)
        }
    }
}
