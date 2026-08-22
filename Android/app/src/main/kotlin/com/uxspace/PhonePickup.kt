package com.uxspace

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.util.Log

/**
 * Notices the phone being picked up, so its screen can come back.
 *
 * While the glasses are worn the phone has no reason to be lit: it is face-down
 * on a desk or in a pocket, and every second of a 6.3-inch OLED is a second of
 * a battery that is also powering the glasses. So it is allowed to sleep, which
 * in an extended desktop it can do without touching them — they are a display
 * group of their own.
 *
 * But it is not merely a battery. It is the trackpad, and the thing whose
 * motion aims the pointer. The moment a hand closes round it, its screen has to
 * be back, or the first swipe lands on a dark panel and does nothing.
 *
 * Hence this. `TYPE_SIGNIFICANT_MOTION` is a one-shot trigger sensor, and on
 * this hardware a *wake-up* one: it is evaluated in the sensor hub rather than
 * by the application processor, so it fires with the screen off and the phone
 * asleep, and costs nothing while nothing is happening. It answers exactly the
 * question being asked — "has this device moved in a way that suggests somebody
 * picked it up" — rather than being an accelerometer poller wearing the
 * question as a costume.
 *
 * One-shot is not a limitation to work around: after firing it disarms itself,
 * which is precisely right. Once the phone is awake there is nothing to detect
 * until it sleeps again, and [arm] is called then.
 */
class PhonePickup(
    context: Context,
    private val onPickedUp: () -> Unit,
) {

    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = sensors?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)

    /** Whether the trigger is currently armed, so arming twice is not two triggers. */
    private var armed = false

    private val listener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            // The sensor disarms itself on firing; reflect that before the
            // callback, which is likely to arm it again.
            armed = false
            Log.i(TAG, "the phone moved")
            onPickedUp()
        }
    }

    /**
     * Whether this phone can answer the question at all.
     *
     * Significant motion is optional hardware, and the battery saver may switch
     * optional sensors off. A phone without it is not broken — its screen
     * simply comes back the ordinary way, by being touched or by its power
     * button — so the caller checks this to decide whether to say anything
     * about it, not whether to carry on.
     */
    val isSupported: Boolean
        get() = sensor != null

    /** Starts watching. Does nothing if already watching, or unsupported. */
    fun arm() {
        val manager = sensors ?: return
        val motion = sensor ?: return
        if (armed) return
        armed = manager.requestTriggerSensor(listener, motion)
        if (!armed) Log.w(TAG, "significant motion refused; the phone will not wake on movement")
    }

    /** Stops watching. */
    fun disarm() {
        val manager = sensors ?: return
        val motion = sensor ?: return
        if (!armed) return
        manager.cancelTriggerSensor(listener, motion)
        armed = false
    }

    private companion object {
        const val TAG = "UxSpace/Pickup"
    }
}
