package com.uxspace.glasses

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display

/**
 * Finds the external display the VITURE glasses present themselves as.
 *
 * The glasses are a presentation-category display; UxSpace shows a `Presentation` on it so the
 * glasses show the workspace while the phone keeps its own screen. UxSpace's own virtual
 * screens (the off-screen buffers that host launched apps) are *also* presentation displays,
 * so they are filtered out by name — picking one of those was the bug that broke this before.
 */
object GlassesDisplay {

    private const val TAG = "UxSpace/Display"

    /**
     * Prefix every UxSpace-owned virtual display name shares. The per-slot UI
     * Presentations are named `uxspace-desktop` / `uxspace-desktop-screenN`, and the
     * per-window bare trusted displays are `uxspace-app-N`. We must filter out *all*
     * of them — picking one of our own as "the glasses" was the bug that put the
     * workspace Presentation on top of our own app display, recursing. The prefix
     * has shifted twice now (was `uxspace-screen`, then `uxspace-desktop`); using
     * the broader `uxspace-` removes the need for future updates if more display
     * categories are added.
     */
    private const val UXSPACE_SCREEN_PREFIX = "uxspace-"

    /**
     * The stand-in panel's name, when the glasses are not attached.
     *
     * Kept here rather than imported, because this module knows nothing about
     * the app that creates it — and the name is the whole contract between
     * them. Deliberately outside [UXSPACE_SCREEN_PREFIX]: displays under that
     * prefix are the app's own per-window ones, and one of those being mistaken
     * for the glasses is a bug this file already carries a comment about.
     */
    private const val SIMULATED_NAME = "simulated-viture"

    /** The glasses' display, or `null` when they are not connected. */
    fun find(context: Context): Display? {
        val displayManager =
            context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

        Log.i(TAG, "displays visible to UxSpace:")
        displayManager.displays.forEach {
            Log.i(
                TAG,
                "  id=${it.displayId} '${it.name}' " +
                    "${it.mode.physicalWidth}x${it.mode.physicalHeight} state=${it.state}",
            )
        }

        // Deliberately not filtering on STATE_OFF. Android blanks an external
        // display while nothing draws on it, and XR glasses then power their
        // panel down for lack of signal — which is the state UxSpace finds them
        // in on a fresh start. Rejecting it made the workspace unreachable
        // exactly when it was needed: the display only wakes once a Presentation
        // attaches, so waiting for it to be awake first never terminates.
        // Verified on a Pixel 9 (Android 17) with Pro 2 XR: the display carries
        // FLAG_PRESENTATION and FLAG_TRUSTED while reporting state OFF.
        val glasses = displayManager
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull { !it.name.startsWith(UXSPACE_SCREEN_PREFIX) }
            // A stand-in only when there is nothing real. Real glasses always
            // win: a simulation that quietly took over from working hardware
            // would be indistinguishable from working hardware, and the one
            // thing worse than no head tracking is head tracking that is not
            // connected to a head.
            ?: displayManager.displays.firstOrNull { it.name == SIMULATED_NAME }
        Log.i(TAG, "glasses display: ${glasses?.let { "id=${it.displayId} '${it.name}'" } ?: "none"}")
        return glasses
    }
}
