package com.uxspace.spatial

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import com.uxspace.glasses.GlassesUsb
import com.uxspace.glasses.HeadTracking
import com.uxspace.glasses.NativeGlasses

/**
 * Hosts the workspace on the VITURE glasses, as an activity living on the
 * glasses' own display.
 *
 * ## Why an activity and not a Presentation
 *
 * A [android.app.Presentation] is the textbook way to put something on a second
 * screen, and it is the wrong tool here. A Presentation is a window belonging
 * to an activity on the *phone's* display, borrowed onto another one; the
 * phone's screen going to sleep therefore takes the workspace with it. That is
 * the opposite of what these glasses are for, where the phone is meant to go
 * dark in a pocket while the glasses carry on.
 *
 * Android will not have it either. When the phone drives an external display as
 * an extended desktop — its own wallpaper, its own shade, its own display and
 * power group — WindowManager refuses a Presentation outright: *"Attempted to
 * add presentation window to a non-suitable display."* The display is a desktop
 * now, not a screen to be borrowed.
 *
 * So the workspace is an activity, launched onto that display and belonging to
 * it. The two consequences are exactly the ones wanted. The phone's screen is
 * in a different power group and can sleep, lock, or be switched off without
 * touching the glasses. And the glasses are held awake on their own, by this
 * window's [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON], which acquires a
 * wake lock against their power group and nobody else's.
 */
class WorkspaceActivity : Activity() {

    companion object {
        private const val TAG = "UxSpace/Workspace"

        /** What one eye of the panel is. */
        private const val PANEL_ASPECT = 16f / 9f
        private const val PANEL_HEIGHT = 1080

        /** How long the panel takes to re-advertise after being asked to change. */
        private const val PANEL_RENEGOTIATION_MS = 4000L

        /**
         * Poses per second, counted on the hardware rather than taken from what
         * it is asked for — it is configured for 120 and delivers this. See
         * `fixtures/measured_device.json` in the driver.
         */
        private const val MEASURED_POSE_RATE_HZ = 118.9f

        /**
         * The workspace, while one is running.
         *
         * An activity on another display cannot be held as a field by whoever
         * asked for it — it is started by intent and Android owns it — so it
         * publishes itself here. Single-instance, so there is never more than
         * one, and null between sessions.
         */
        @Volatile
        var current: WorkspaceActivity? = null
            private set

        /**
         * Puts the workspace on [display].
         *
         * Returns false when the launch is refused, which is not fatal and not
         * rare: the display can appear a moment before it will accept an
         * activity, and the next attempt succeeds.
         */
        fun show(context: Context, display: Display): Boolean = runCatching {
            val options = ActivityOptions.makeBasic().apply {
                launchDisplayId = display.displayId
                // The whole panel, and this is not a nicety.
                //
                // An extended desktop puts a launched activity in a freeform
                // window — it is a desktop, so that is the reasonable default —
                // and the workspace came up occupying a little over half the
                // panel with Android's wallpaper and taskbar around it. On a
                // screen you wear, unused panel is not wasted space but lost
                // field of view: the picture is already only fifty degrees
                // across, and a window covering half of it is a picture
                // covering half a person's world.
                //
                // Launch bounds are the public way to say where a freeform
                // window goes. Given the display's own bounds it goes
                // everywhere, and [hideSystemBars] takes care of what would
                // otherwise be drawn on top.
                // The panel's own pixels, from its current mode.
                //
                // Not `getRectSize`, which is what this asked first and which
                // reports the *app-usable* area — on a display running a
                // desktop that is the default window size, and the workspace
                // came up 575 by 747 on a panel 3840 across. The mode knows how
                // many pixels are being scanned, which is the question.
                val mode = display.mode
                launchBounds = android.graphics.Rect(
                    0, 0, mode.physicalWidth, mode.physicalHeight,
                )
            }
            context.startActivity(
                Intent(context, WorkspaceActivity::class.java)
                    // Its own task on its own display, and not one the phone's
                    // recents should offer to bring back onto the phone.
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION),
                options.toBundle(),
            )
            true
        }.getOrElse {
            android.util.Log.w(TAG, "the glasses would not take the workspace yet: ${it.message}")
            false
        }
    }

    private var surfaceView: WorkspaceSurfaceView? = null
    private var headTracking: HeadTracking? = null

    /** The display this is running on. Never the phone's. */
    private val hostDisplay: Display
        get() = display ?: windowManager.defaultDisplay

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        // Holds *this* display awake. In an extended desktop the glasses are
        // their own power group, so this keeps them lit without keeping the
        // phone lit, which is the whole point of the arrangement.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The phone locking must not take the workspace down with it. Someone
        // wearing the glasses has every reason to lock the phone and put it
        // away, and that is not a reason to stop drawing.
        setShowWhenLocked(true)
        // Before the content view: this decides how the view is *laid out*, and
        // deciding it afterwards leaves the first layout inset by the system
        // bars. Thirty rows of a 1080 panel is most of a degree of field of
        // view, and it also puts the surface at 1920x1050 while the geometry is
        // being built for 1920x1080 — a three per cent stretch nobody would
        // name but everybody would feel.
        window.setDecorFitsSystemWindows(false)
        val view = WorkspaceSurfaceView(this)
        surfaceView = view
        setContentView(view)
        // And this after it: there is no insets controller until there is a
        // decor view to control, and asking early is a null dereference rather
        // than a no-op.
        hideSystemBars()
        WorkspaceController.register(view.workspaceRenderer)
        // On the VITURE glasses the field-of-view edges are hard to see, so render into a
        // centred band; a plain external display can use its whole height.
        val onGlasses = GlassesUsb.isConnected(this)
        WorkspaceController.setScreenBand(if (onGlasses) 0.83f else 1.0f)
        describePanelToRenderer(view)
        // Drive the camera from the glasses' head pose, so the screens stay world-fixed.
        // The pose-stream watchdog inside HeadTracking flips the controller's
        // headTrackingActive flag on start/stop transitions, which (a) ungrays the FREE
        // toggle in the toolbars and (b) auto-reverts to PINNED when DOF dies.
        val renderer = view.workspaceRenderer
        val simulate = WorkspaceController.simulatedHeadMotion
        headTracking = HeadTracking(
            this,
            onPose = { w, x, y, z -> renderer.setHeadPose(w, x, y, z) },
            onPosition = { x, y, z -> renderer.setHeadPosition(x, y, z) },
            use6Dof = { WorkspaceController.carina6Dof },
            simulate = simulate >= 0,
            simulatedMotion = simulate.coerceAtLeast(0),
        ).also { tracking ->
            tracking.onStreamingChanged = { streaming ->
                WorkspaceController.headTrackingActive = streaming
                // The panel is spoken to over the same USB session the poses
                // come on, so there is nothing to say to it until they arrive.
                // Doing this in onCreate sent the command into a closed session
                // and got a quiet -1 back.
                //
                // Asking it to change re-enumerates the display and builds a new
                // Presentation, which picks its mode from the list the panel
                // offers *then* — so there is nothing more to do here.
                if (streaming && !reconcilePanelWithRenderer(WorkspaceController.isStereo)) {
                    choosePreferredMode()
                }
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
        // The frame the panel wants: one picture per eye in 2D, two side by side
        // in stereo. Not the largest mode on offer — 3840x2160 is also 16:9 and
        // would be chosen by size, then thrown away scaling down to a panel that
        // is 1920x1080 per eye.
        val targetAspect = if (stereo) 2f * PANEL_ASPECT else PANEL_ASPECT
        val wanted = hostDisplay.supportedModes
            .filter { it.physicalHeight >= PANEL_HEIGHT }
            .filter {
                // Only a mode the panel can show as it stands. A 3840x2160 mode
                // is offered and is also 16:9, and asking for it gives a surface
                // twice as tall as the panel scans: the compositor squashes it
                // back, but the render was built for the wrong shape, so the
                // world comes out stretched sideways. Once such a request is
                // stored it survives the mode changes that follow, which is how
                // it went unnoticed.
                it.physicalHeight == PANEL_HEIGHT
            }
            .minWithOrNull(
                compareBy(
                    { kotlin.math.abs(it.physicalWidth.toFloat() / it.physicalHeight - targetAspect) },
                    { -it.refreshRate },
                ),
            )

        val currentMode = hostDisplay.mode
        if (wanted == null) {
            // Nothing on offer fits. Withdrawing any earlier request matters more
            // than making a new one: the stored preference was chosen from a list
            // the panel has since replaced.
            android.util.Log.i(TAG, "no mode ${PANEL_HEIGHT} high on offer; clearing the request")
            // Zero means "no preference". Leaving a mode id behind is worse than
            // having none: it names a mode from a list the panel has replaced.
            window.attributes = window.attributes.apply { preferredDisplayModeId = 0 }
            WorkspaceController.requestDisplayMode(hostDisplay.displayId, 0, 0, 0f)
            recoverFromACollapsedPanel(stereo)
            return
        }
        if (wanted.modeId == currentMode.modeId) return
        android.util.Log.i(
            TAG,
            "asking for ${wanted.physicalWidth}x${wanted.physicalHeight} " +
                "@ ${wanted.refreshRate} Hz (display is on " +
                "${currentMode.physicalWidth}x${currentMode.physicalHeight})",
        )
        // This window's own preference, which needs no permission and no helper.
        //
        // Asking through the privileged helper was the only route at first, and
        // it is the wrong one for this: the request is made while the panel is
        // renegotiating, which is exactly when the helper is still working its
        // way through DISCOVERING and CONNECTING, so it was dropped almost every
        // time. What that cost is not subtle — Android picks a mode itself when
        // nobody asks, and it picks the smallest the panel offers. The panel
        // then scans 640x480 and stops advertising anything better.
        //
        // An activity holding a window on the display can just say which mode it
        // wants. Same effect here, since this window covers the panel, and it
        // takes effect immediately rather than whenever a helper turns up.
        window.attributes = window.attributes.apply { preferredDisplayModeId = wanted.modeId }
        // And through the helper as well, which outlives this window and so
        // holds the panel in the mode across the gap when it is torn down.
        WorkspaceController.requestDisplayMode(
            hostDisplay.displayId,
            wanted.physicalWidth,
            wanted.physicalHeight,
            wanted.refreshRate,
        )
    }

    /**
     * Gets the panel out of its fallback mode, which it cannot leave by itself.
     *
     * Switching into side-by-side renegotiates the video link, and if nothing
     * asks for a specific mode while that is happening, Android picks one — and
     * what it picks is 640x480, the smallest thing on offer. The panel then
     * scans 640x480 and *stops advertising anything else*, so the next attempt
     * to choose a mode has an empty list and gives up. That is a stable state:
     * it survives restarting the app, and until now it took unplugging the
     * glasses to leave it.
     *
     * Asking for 2D drives another renegotiation, which is what brings the full
     * mode list back. Only from stereo, and only once per collapse — 2D with no
     * usable mode is a different problem, and asking again from within the
     * change would be a loop.
     */
    /** Set while a recovery is in flight, so the mode changes it causes do not start another. */
    private var recoveringPanel = false

    private fun recoverFromACollapsedPanel(stereo: Boolean) {
        if (!stereo || recoveringPanel) return
        recoveringPanel = true
        android.util.Log.w(
            TAG,
            "the panel has collapsed to its fallback mode and offers nothing usable; " +
                "asking for 2D to make it re-advertise",
        )
        // Both together: the renderer has to stop drawing pairs at the same
        // moment the panel stops splitting them, or one eye gets half a picture.
        WorkspaceController.setStereo(false)
        surfaceView?.postDelayed({ recoveringPanel = false }, PANEL_RENEGOTIATION_MS)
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
        // What the panel is in, not what the display looks like. The display's
        // shape means nothing while it renegotiates, and reading it then made
        // every new Presentation decide the panel disagreed and switch it again,
        // round and round.
        WorkspaceController.observePanelMode(com.uxspace.glasses.NativeGlasses.getDisplayMode())
        val wanted = if (stereo) {
            WorkspaceController.DISPLAY_MODE_SBS_3D
        } else {
            WorkspaceController.DISPLAY_MODE_2D
        }
        if (WorkspaceController.panelMode == wanted) return false
        android.util.Log.i(
            TAG,
            "panel is in 0x%02X but the renderer is %s; asking for 0x%02X".format(
                WorkspaceController.panelMode,
                if (stereo) "stereo" else "mono",
                wanted,
            ),
        )
        // Anything asked for before was chosen from the list the panel offered
        // *then*, and it is about to offer a different one. Leaving a stale
        // preference in place is how the display ends up in a mode nobody
        // currently wants.
        WorkspaceController.requestDisplayMode(hostDisplay.displayId, 0, 0, 0f)
        WorkspaceController.setPanelDisplayMode(wanted)
        return true
    }

    /**
     * Re-checks the display's mode after it has changed under us.
     *
     * Android picks a mode of its own when the glasses re-advertise, and it does
     * not pick the one the panel shows: after a switch into side-by-side it
     * settled on a logical 3840x2160 over a panel scanning 3840x1080, which
     * makes every viewport half as wide as it should be and the world twice as
     * large. Nothing looked again, because the only check ran once at startup.
     */
    fun onDisplayChanged() {
        choosePreferredMode()
        // A mode change resizes the panel under the window.
        claimTheWholePanel()
        // A mode change moves the presentation deadline with it, and in and out
        // of side-by-side it halves or doubles what one eye is.
        matchPredictionToDisplay()
        surfaceView?.let(::describePanelToRenderer)
    }

    /**
     * Tells the renderer what one eye of this panel is, in pixels and in
     * degrees.
     *
     * Both used to be constants: 16:9 and the 25.76° a Pro 2 spans. That is
     * right for the glasses this was built against and wrong for others, and
     * the two errors are not equally forgivable. A wrong **angle** scales the
     * world — everything a little large or a little small, which nobody
     * notices without something to compare against. A wrong **shape** stretches
     * it, and the Beast is genuinely 16:10, so drawing 16:9 on one would make
     * every circle an oval.
     *
     * So the shape is read off the display, which knows it, and the angle comes
     * from the driver's table keyed by USB product id — because a field of view
     * is a property of lenses and there is nothing to read it from. Unknown
     * glasses get their own shape and the Pro 2's angle, which is the
     * forgivable half of the mistake, and the zoom control corrects the rest.
     */
    private fun describePanelToRenderer(view: WorkspaceSurfaceView) {
        val onGlasses = GlassesUsb.isConnected(this)
        val mode = hostDisplay.mode
        // Whether an eye gets half the frame is the *panel's* business, not the
        // renderer's. In side-by-side the panel cuts every frame down the
        // middle and sends half to each eye — whatever is drawn into it, and
        // whether or not the renderer thinks it is drawing a stereo pair.
        //
        // Asking the renderer instead gave 3840 pixels to one eye during the
        // moment the two disagreed, which is a vertical field of view of 14
        // degrees where it should be 26: the whole world at half scale, from
        // one badly-timed reading.
        val panelSplits = NativeGlasses.getDisplayMode() == WorkspaceController.DISPLAY_MODE_SBS_3D
        val eyeWidth = if (panelSplits) mode.physicalWidth / 2 else mode.physicalWidth
        val eyeHeight = mode.physicalHeight
        // A shape no panel has is a shape read mid-switch: the glasses
        // re-advertise when the mode changes, and for a moment the display
        // reports the one it is leaving. `onDisplayChanged` asks again once it
        // has settled.
        if (eyeWidth * 9 < eyeHeight * 12) {
            android.util.Log.i(
                TAG,
                "panel reports ${eyeWidth}x$eyeHeight an eye, which is no panel — " +
                    "waiting for it to settle",
            )
            return
        }
        val productId = GlassesUsb.attachedProductId(this)
        val fov = NativeGlasses.fovForPanel(productId, eyeWidth, eyeHeight)

        val info = FloatArray(4)
        if (NativeGlasses.modelInfo(productId, info) == 0) {
            android.util.Log.i(
                TAG,
                "panel: %dx%d an eye, %.1f° across the diagonal, %.1f° vertical%s".format(
                    eyeWidth, eyeHeight, info[0], fov,
                    if (info[3] > 0.5f) "" else " (from the datasheet, not measured)",
                ),
            )
        } else {
            android.util.Log.i(
                TAG,
                ("panel: %dx%d an eye, %.1f° vertical — glasses 0x%04X are not in the table, " +
                    "so the angle is the Pro 2's and the shape is this panel's").format(
                    eyeWidth, eyeHeight, fov, productId,
                ),
            )
        }
        view.workspaceRenderer.setGlassesPanel(onGlasses, eyeWidth, eyeHeight, fov)
    }

    /**
     * Takes the status bar, the navigation bar and the caption off the panel.
     *
     * Every pixel of these glasses is one of fifty degrees, and a status bar
     * across the top of them is a status bar across the top of the world. On a
     * phone the same furniture costs a strip nobody was using; here it costs
     * field of view, and it is showing the *phone's* notifications on a display
     * that is meant to be somewhere else entirely.
     *
     * `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` rather than a hard hide, so they
     * can still be summoned deliberately — the workspace has no business
     * permanently confiscating the system's own affordances.
     */
    private fun hideSystemBars() {
        window.setDecorFitsSystemWindows(false)
        val controller = window.insetsController
        if (controller == null) {
            android.util.Log.w(TAG, "no insets controller; the system bars stay where they are")
        }
        controller?.let { controller ->
            controller.hide(
                android.view.WindowInsets.Type.statusBars()
                    or android.view.WindowInsets.Type.navigationBars()
                    or android.view.WindowInsets.Type.captionBar(),
            )
            controller.systemBarsBehavior =
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // A cutout on the phone is a notch; on a panel that reports none this
        // is simply a statement that nothing may be inset.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /**
     * Tells the tracker how far ahead to predict, from what this display says
     * about its own timing.
     *
     * A pose is old before it is ever drawn, and the age is not a mystery — it
     * is a sum of things the system will state if asked. A sample is up to one
     * pose interval stale when the renderer picks it up, half of that on
     * average, and the device delivers 118.9 of them a second. Android then
     * wants [Display.getPresentationDeadlineNanos] between a frame being
     * submitted and its photons, and reports the offset from vsync at which an
     * app is woken to start drawing.
     *
     * Add those and the pose being drawn describes where the head *was*, by
     * something like a sixtieth of a second. At an unhurried forty-five degrees
     * a second that is most of a degree; at the speed of a real glance it is
     * several, and it is felt as the world lagging behind the head — the exact
     * complaint that starts every conversation about XR latency.
     *
     * Predicting forward by that amount is the standard answer and it was
     * already implemented and switched off: the lookahead defaulted to zero and
     * nothing ever set it, so the extrapolation ran and multiplied by nought.
     *
     * Derived rather than chosen, because the numbers differ per display and
     * per mode. Clamped in the driver to a tenth of a second, and deliberately
     * not padded: over-predicting is worse than under-predicting, since it
     * shows up as the world springing back when the head stops.
     */
    private fun matchPredictionToDisplay() {
        val display = hostDisplay
        val poseIntervalMs = 1000f / MEASURED_POSE_RATE_HZ
        val deadlineMs = display.presentationDeadlineNanos / 1_000_000f
        val vsyncOffsetMs = display.appVsyncOffsetNanos / 1_000_000f
        // Half a pose interval is the average staleness of the sample the
        // renderer picked up; the rest is the road from submission to photons.
        val lookaheadMs = poseIntervalMs / 2f + (deadlineMs - vsyncOffsetMs).coerceAtLeast(0f)
        android.util.Log.i(
            TAG,
            "predicting %.1f ms ahead (pose %.1f, deadline %.1f, vsync offset %.1f)".format(
                lookaheadMs, poseIntervalMs, deadlineMs, vsyncOffsetMs,
            ),
        )
        NativeGlasses.setLookaheadMs(lookaheadMs)
    }

    /**
     * Asks for the whole panel, because the window this was given is a fraction
     * of it.
     *
     * Android drives the glasses as an extended desktop, so it launches
     * activities into freeform windows — and it sized this one 575 by 747 on a
     * panel 3840 across, with the system wallpaper filling the rest. On a screen
     * somebody wears, unused panel is not spare room: it is field of view that
     * was paid for and is not being shown.
     *
     * Launch bounds were the obvious answer and are not enough; the desktop
     * sizes the window regardless. An app cannot resize its own freeform task
     * and cannot ask to be launched fullscreen — the windowing mode is a hidden
     * option, and starting the activity from shell is refused because it is not
     * exported, which is correct. So the request goes through the privileged
     * helper, which resizes an already-running task in one call.
     *
     * Repeated on every start rather than done once: the panel changes shape
     * when it switches between 2D and side-by-side, and a window sized for one
     * is the wrong size for the other.
     */
    private fun claimTheWholePanel() {
        val resize = WorkspaceController.resizeTask ?: run {
            android.util.Log.i(TAG, "no privileged helper — the window stays whatever size it was given")
            return
        }
        val mode = hostDisplay.mode
        resize(taskId, 0, 0, mode.physicalWidth, mode.physicalHeight)
        android.util.Log.i(
            TAG,
            "asked for the whole panel: ${mode.physicalWidth}x${mode.physicalHeight}",
        )
    }

    override fun onStart() {
        super.onStart()
        claimTheWholePanel()
        // The display's timing is known once there is a window on it, and it
        // changes when the panel does — so this is asked again on every start
        // and on every display change rather than once.
        matchPredictionToDisplay()
        // Choosing a mode needs only the display's own list and the helper, not
        // the glasses' USB session — so it happens as soon as there is a window,
        // rather than waiting for poses. Idempotent: it returns at once when the
        // display is already where it should be.
        choosePreferredMode()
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

    /**
     * Takes the workspace down. Named for what callers want; the teardown itself
     * happens in [onDestroy], because an activity may also be finished by the
     * system and that must clean up just as thoroughly.
     */
    fun dismiss() = finish()

    /** Whether the workspace is up. Kept for the callers that used to ask a dialog. */
    val isShowing: Boolean
        get() = !isFinishing && !isDestroyed

    override fun onDestroy() {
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
        if (current === this) current = null
        super.onDestroy()
    }
}
