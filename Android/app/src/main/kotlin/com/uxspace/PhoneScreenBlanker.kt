package com.uxspace

import android.app.Activity
import android.graphics.Color
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Keeps the phone's screen technically on while showing nothing and drawing
 * almost no power.
 *
 * The phone's display going to sleep takes the glasses with it: the external
 * display disappears, the workspace goes with it, and coming back means waking
 * the phone. Letting it sleep is therefore not an option, and leaving it lit is
 * a waste — it is a bright panel in a pocket, showing a control screen nobody is
 * looking at because they are wearing the thing it is driving.
 *
 * So the panel stays awake, black, and as dim as the window can ask for. On the
 * OLED this phone has, black pixels are off pixels: the saving is most of what
 * turning the screen off would have given, without losing the display that
 * matters.
 *
 * This is what the third-party "blacker" apps do. Doing it here means it can
 * follow the workspace rather than being switched on by hand, and it can be
 * lifted the moment someone touches the phone.
 */
class PhoneScreenBlanker(private val activity: Activity) {

    private var overlay: View? = null

    /** Whether the phone's screen is currently held awake and blanked. */
    var isBlanked: Boolean = false
        private set

    /**
     * Turns blanking on or off.
     *
     * Safe to call repeatedly with the same value; only a change does anything.
     */
    fun setBlanked(blanked: Boolean) {
        if (blanked == isBlanked) return
        isBlanked = blanked
        if (blanked) attach() else detach()
    }

    /**
     * Lifts the blanking unless the glasses are still there to justify it.
     *
     * Blanking is only ever worth having while something else is being looked
     * at. Held on with no glasses session behind it, this is a phone showing a
     * black screen at zero brightness that does not respond to being looked at
     * — which is indistinguishable from a dead one, and was taken for one.
     *
     * Called wherever the session might have ended without anyone saying so:
     * the display list changing, the activity pausing, the workspace going
     * away. Costs nothing when there was nothing to lift.
     */
    fun liftUnlessJustified(glassesAttached: Boolean) {
        if (!isBlanked || glassesAttached) return
        Log.i(TAG, "no glasses session to blank for; giving the phone its screen back")
        setBlanked(false)
    }

    /**
     * Lifts the blanking because someone touched the phone, and reports whether
     * it had been on — so the caller can swallow the touch that woke it rather
     * than passing a tap on a black screen to whatever was underneath.
     */
    fun wakeOnTouch(): Boolean {
        if (!isBlanked) return false
        setBlanked(false)
        return true
    }

    private fun attach() {
        val window = activity.window ?: return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = WindowManager.LayoutParams().apply {
            copyFrom(window.attributes)
            // Zero is as dark as a window may ask for. It is not off — the panel
            // is still scanning — but with nothing but black on it there is
            // almost nothing to light.
            screenBrightness = 0f
        }

        val view = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            // A single line, barely legible, so that a phone found face-up in a
            // bag is recognisably doing something rather than broken.
            addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.phone_screen_blanked)
                    setTextColor(Color.argb(40, 255, 255, 255))
                    textSize = 12f
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { gravity = Gravity.CENTER },
            )
            setOnClickListener { setBlanked(false) }
        }
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay = view
        Log.i(TAG, "phone screen blanked; the glasses keep their display")
    }

    private fun detach() {
        val window = activity.window
        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.let { w ->
            w.attributes = WindowManager.LayoutParams().apply {
                copyFrom(w.attributes)
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
        Log.i(TAG, "phone screen restored")
    }

    private companion object {
        const val TAG = "UxSpace/Blank"
    }
}
