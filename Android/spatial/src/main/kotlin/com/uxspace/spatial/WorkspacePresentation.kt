package com.uxspace.spatial

import android.app.Presentation
import android.content.Context
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import com.uxspace.glasses.GlassesUsb
import com.uxspace.glasses.HeadTracking

/**
 * Hosts the workspace on the VITURE glasses.
 *
 * A [Presentation] is a window bound to a specific [Display]; showing it on the glasses'
 * display takes that display over from mirroring, so the glasses show the 3D workspace while
 * the phone keeps showing the control panel — two independent screens, no DeX required.
 */
class WorkspacePresentation(
    outerContext: Context,
    display: Display,
) : Presentation(outerContext, display) {

    private companion object {
        const val TAG = "UxSpace/Presentation"

        /** What one eye of the panel is. */
        const val PANEL_ASPECT = 16f / 9f
        const val PANEL_HEIGHT = 1080
    }

    private var surfaceView: WorkspaceSurfaceView? = null
    private var headTracking: HeadTracking? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = WorkspaceSurfaceView(context)
        surfaceView = view
        setContentView(view)
        WorkspaceController.register(view.workspaceRenderer)
        // On the VITURE glasses the field-of-view edges are hard to see, so render into a
        // centred band; a plain external display can use its whole height.
        WorkspaceController.setScreenBand(if (GlassesUsb.isConnected(context)) 0.83f else 1.0f)
        // Drive the camera from the glasses' head pose, so the screens stay world-fixed.
        // The pose-stream watchdog inside HeadTracking flips the controller's
        // headTrackingActive flag on start/stop transitions, which (a) ungrays the FREE
        // toggle in the toolbars and (b) auto-reverts to PINNED when DOF dies.
        val renderer = view.workspaceRenderer
        headTracking = HeadTracking(
            context,
            onPose = { w, x, y, z -> renderer.setHeadPose(w, x, y, z) },
            onPosition = { x, y, z -> renderer.setHeadPosition(x, y, z) },
            use6Dof = { WorkspaceController.carina6Dof },
        ).also { tracking ->
            tracking.onStreamingChanged = { streaming ->
                WorkspaceController.headTrackingActive = streaming
                // The panel is spoken to over the same USB session the poses
                // come on, so there is nothing to say to it until they arrive.
                // Doing this in onCreate sent the command into a closed session
                // and got a quiet -1 back.
                if (streaming) choosePreferredMode()
            }
            tracking.start()
        }
        // The DOF-retry button's hook (WorkspaceController.retryHeadTracking) is owned by
        // MainActivity, which routes it through restartHeadTracking() and reports the
        // success / failure outcome — so we don't wire it here.
    }

    /**
     * Asks for the display mode the workspace wants, rather than taking what
     * Android picked.
     *
     * This is not a nicety. Putting the glasses into their side-by-side mode
     * makes them re-advertise, and the modes they then offer include
     * 3840x1080 — but Android settled on 640x480 and stayed there, so the stereo
     * pair had nowhere to go. Nothing had asked for anything.
     *
     * And a window cannot ask. Setting `preferredDisplayModeId` is a request the
     * display service is free to ignore, and here it is ignored; the change has
     * to come from the privileged helper, which has the uid for it.
     *
     * The rule is: in stereo, the widest mode that is at least twice as wide as
     * it is tall, because that is one full picture per eye. Otherwise the
     * largest ordinary mode. Refresh rate breaks ties, since a faster panel
     * halves how long a frame waits to be seen.
     */
    private fun choosePreferredMode() {
        val stereo = WorkspaceController.isStereo
        // Asking the panel to change re-enumerates the display and builds a new
        // Presentation, which will choose a mode from the list the panel offers
        // *then*. Choosing one from the current list would be choosing from a
        // list about to be replaced.
        if (reconcilePanelWithRenderer(stereo)) return
        // The frame the panel wants: one picture per eye in 2D, two side by side
        // in stereo. Not the largest mode on offer — 3840x2160 is also 16:9 and
        // would be chosen by size, then thrown away scaling down to a panel that
        // is 1920x1080 per eye.
        val targetAspect = if (stereo) 2f * PANEL_ASPECT else PANEL_ASPECT
        val wanted = display.supportedModes
            .filter { it.physicalHeight >= PANEL_HEIGHT }
            .minWithOrNull(
                compareBy(
                    { kotlin.math.abs(it.physicalWidth.toFloat() / it.physicalHeight - targetAspect) },
                    { it.physicalWidth.toLong() * it.physicalHeight },
                    { -it.refreshRate },
                ),
            )
            ?: return

        val current = display.mode
        if (wanted.modeId == current.modeId) return
        android.util.Log.i(
            TAG,
            "asking for ${wanted.physicalWidth}x${wanted.physicalHeight} " +
                "@ ${wanted.refreshRate} Hz (display is on " +
                "${current.physicalWidth}x${current.physicalHeight})",
        )
        WorkspaceController.requestDisplayMode(
            display.displayId,
            wanted.physicalWidth,
            wanted.physicalHeight,
            wanted.refreshRate,
        )
    }

    /**
     * Puts the panel back in step with what is being drawn.
     *
     * The glasses keep their display mode across an app restart — they are a
     * separate device and nobody told them otherwise. So a session that ended in
     * side-by-side comes back to a renderer drawing one image into a frame the
     * glasses are still splitting between the eyes, and each eye gets half a
     * desktop. Only worth acting on when the two disagree, since changing it
     * renegotiates the video link.
     */
    private fun reconcilePanelWithRenderer(stereo: Boolean): Boolean {
        val mode = display.mode
        if (mode.physicalHeight <= 0) return false
        val panelIsSplit = mode.physicalWidth.toFloat() / mode.physicalHeight >= 1.5f * PANEL_ASPECT
        if (panelIsSplit == stereo) return false
        val wanted = if (stereo) {
            WorkspaceController.DISPLAY_MODE_SBS_3D
        } else {
            WorkspaceController.DISPLAY_MODE_2D
        }
        android.util.Log.i(
            TAG,
            "panel is ${if (panelIsSplit) "split" else "whole"} but the renderer is " +
                "${if (stereo) "stereo" else "mono"}; asking for 0x%02X".format(wanted),
        )
        WorkspaceController.setPanelDisplayMode(wanted)
        return true
    }

    override fun onStart() {
        super.onStart()
        surfaceView?.onResume()
    }

    /**
     * Re-attempt head-tracking startup. No-op if it's already running. Used to recover
     * from the startup race where the glasses' DisplayPort side enumerates before the USB
     * IMU endpoint — without this hook, the first `HeadTracking.start()` returns with no
     * device found and DOF stays dead for the session. Wired by [com.uxspace.MainActivity]
     * from its `USB_DEVICE_ATTACHED` handler.
     */
    fun retryHeadTracking() {
        headTracking?.start()
    }

    /**
     * Force-restart head tracking with a full SDK teardown first. Used after a USB
     * rescan (from the DOF-stall watchdog): the prior SDK handle is bound to a USB
     * device file the kernel just removed, so we have to release it cleanly before
     * the post-bind attach intent triggers a fresh `start()`.
     */
    fun restartHeadTracking() {
        headTracking?.stop()
        headTracking?.start()
    }

    override fun onStop() {
        surfaceView?.onPause()
        super.onStop()
    }

    override fun dismiss() {
        headTracking?.stop()
        headTracking = null
        WorkspaceController.headTrackingActive = false
        surfaceView?.let { view ->
            WorkspaceController.unregister(view.workspaceRenderer)
            view.queueEvent {
                // Force-stop the launched apps before releasing their displays, so they close
                // rather than being relocated onto the phone's screen.
                view.workspaceRenderer.closeAllWindows()
                view.workspaceRenderer.releaseAll()
            }
            // Outside queueEvent: the decoder is not a GL resource, and the GL
            // thread is about to stop.
            view.workspaceRenderer.shutdownPanorama()
            view.onPause()
        }
        surfaceView = null
        super.dismiss()
    }
}
