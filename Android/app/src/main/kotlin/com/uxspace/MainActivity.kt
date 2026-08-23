package com.uxspace

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.uxspace.databinding.ActivityMainBinding
import com.uxspace.desktop.WorkspaceSettings
import com.uxspace.desktop.DesktopWallpaperStore
import com.uxspace.desktop.WallpaperSource
import com.uxspace.glasses.GlassesDisplay
import com.uxspace.glasses.NativeGlasses
import com.uxspace.privileged.PairingNotifier
import com.uxspace.privileged.PrivilegedService
import com.uxspace.privileged.PrivilegedService.State
import com.uxspace.spatial.WorkspaceController
import com.uxspace.spatial.WorkspaceRenderer

/**
 * The phone-side control panel — UxSpace's input device.
 *
 * One activity, three scenes swapped by state:
 *
 *  - **Wizard** (`PrivilegedService.state != READY`) walks the user through wireless-debugging
 *    activation: turn on Wireless Debugging, then enter the 6-digit pairing code. The splash
 *    image sits at the top as a hero banner.
 *  - **Waiting** (paired but no glasses) — centered "Connect your VITURE glasses".
 *  - **Main** (paired + glasses connected) — the existing toolbar (view mode, capture, screen
 *    layout, screen size, keyboard) over the trackpad. The phone shows no app list — the
 *    glasses do, and the phone drives them.
 */
/**
 * Intent extra declaring how a 360° video packs its eyes, for senders that know:
 * 0 monoscopic, 1 over-under, 2 side-by-side.
 *
 * Android surfaces neither the `st3d` nor the `sv3d` box through its media APIs,
 * so without this UxSpace has only the file name and the frame shape to go on.
 */
const val EXTRA_PANORAMA_LAYOUT = "com.uxspace.extra.PANORAMA_LAYOUT"

/**
 * Debug-only intent extra that runs [com.uxspace.spatial.DisplayModeProbe].
 *
 * The panel's mode numbers are not documented and there is no way to ask which
 * exist, so the only way to find a mode faster than 60 Hz is to try each and
 * watch what Android ends up with. Ignored in release builds, where deliberately
 * blanking someone's glasses is not a feature.
 */
const val EXTRA_PROBE_DISPLAY_MODES = "com.uxspace.extra.PROBE_DISPLAY_MODES"

/**
 * Debug-only intent extra forcing the projection: 0 full sphere, 1 VR180,
 * 2 a flat screen.
 *
 * The settings panel is the way a person chooses this. A panel on a display
 * only the glasses can see is not reachable from a test harness, and geometry
 * is the one thing no test off the device can judge — so debug builds take it
 * from an intent as well.
 */
const val EXTRA_PANORAMA_PROJECTION = "com.uxspace.extra.PANORAMA_PROJECTION"

/** Debug-only intent extra switching side-by-side stereo on or off. */
const val EXTRA_STEREO = "com.uxspace.extra.STEREO"

/**
 * Debug-only intent extra putting the two eyes the other way round.
 *
 * The `right_left`, `bottom_top` and `_rl` variants differ from their forward
 * counterparts in nothing but this, and a test file made by hand carries no
 * metadata to say which it is.
 */
const val EXTRA_SWAP_EYES = "com.uxspace.extra.SWAP_EYES"

/**
 * Debug-only intent extra naming which pair of complementary colours an
 * anaglyph frame was encoded for: 0 red/cyan, 1 green/magenta, 2 yellow/blue.
 */
const val EXTRA_ANAGLYPH_PAIR = "com.uxspace.extra.ANAGLYPH_PAIR"

/**
 * Debug-only intent extra sending a raw display-mode number to the glasses.
 *
 * `0x31` and `0x32` are the two the vendor SDK was seen to build; the numbering
 * leaves obvious neighbours, and the SDK has a separate 2D/3D call that is not
 * mapped, so which number actually makes the panel split a frame between the
 * eyes is an open question that only the hardware can answer.
 */
const val EXTRA_DISPLAY_MODE = "com.uxspace.extra.DISPLAY_MODE"

/**
 * Debug-only intent extra recentring the view on where the head is now.
 *
 * The workspace is world-fixed, so it stays where it was left — which is
 * correct, and means a test harness that cannot pick the glasses up needs a way
 * to bring it back in front of them.
 */
const val EXTRA_RECENTRE = "com.uxspace.extra.RECENTRE"

/**
 * Debug-only intent extra that stands in for the glasses when none are
 * attached: `0` off, `1` in 2D, `2` in side-by-side.
 *
 * Creates a trusted virtual display the size the panel really is and lets the
 * driver simulate the head. What is *not* simulated is the phone — its
 * gyroscope, its sensors, its volume keys, its scheduler and its GPU are the
 * ones that will run this — so a session under it is a session on the target
 * hardware minus the panel.
 *
 * Add [EXTRA_CAPTURE_TO] to photograph the result, which is the only way to see
 * what the geometry did without a pair of glasses to put on.
 */
const val EXTRA_SIMULATE_GLASSES = "com.uxspace.extra.SIMULATE_GLASSES"

/**
 * Debug-only intent extra: write the stand-in panel's newest frame to this
 * path.
 *
 * `screencap` will not photograph a virtual display, so the frame is taken from
 * the ImageReader behind it instead.
 */
const val EXTRA_CAPTURE_TO = "com.uxspace.extra.CAPTURE_TO"

/** Debug-only intent extra: what the simulated head does, 0 still, 1 turning. */
const val EXTRA_SIMULATED_MOTION = "com.uxspace.extra.SIMULATED_MOTION"

class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding

    /**
     * Keeps the phone's screen awake and black, for whoever asks for it.
     *
     * It used to be the answer to a problem that no longer exists: the phone
     * sleeping took the glasses' display with it, so the screen had to stay on,
     * and black was the cheapest way to have it on. On an extended desktop the
     * glasses are their own display group and the phone may simply sleep, which
     * is cheaper than any shade of black.
     *
     * It is kept because a lit-but-black screen and a sleeping one are not the
     * same thing to use: a black one wakes on the first touch, where a sleeping
     * one wants a press or a pick-up first. Off by default; see [PhonePickup]
     * for what happens instead.
     */
    private val screenBlanker by lazy { PhoneScreenBlanker(this) }

    /**
     * The workspace, while one is running.
     *
     * Read through the activity's own registry rather than held here: it lives
     * on the glasses' display and Android owns its lifetime, so a field here
     * would go stale the moment the system finished it.
     */
    private val workspace: com.uxspace.spatial.WorkspaceActivity?
        get() = com.uxspace.spatial.WorkspaceActivity.current

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Virtual display id whose text field is currently focused, or -1. Set by the
     *  accessibility service's focus events; drives the auto-open of the phone keyboard
     *  and the routing of typed text back via [PrivilegedService.text]. */
    private var focusedAppDisplayId: Int = -1

    /** Last value of [keyboardField] so [forwardKeyboardDelta] can compute insertions
     *  and deletions per text-change event. */
    private var lastKeyboardText: String = ""

    /** Desktop index waiting for a wallpaper pick result. −1 = none in flight. */
    private var pendingWallpaperDesktopIdx: Int = -1

    /** Caps diagnostic mouse logs so a steady stream of events doesn't drown logcat. */
    private var mouseDiagFrameCount: Int = 0

    /**
     * Phone-side photo picker for wallpaper. Triggered from the in-glasses settings
     * panel via [WorkspaceController.pickWallpaperFromDevice] (the panel lives on a
     * VirtualDisplay and can't host the picker dialog itself). On a successful pick
     * we take a persistable URI permission so the URI keeps working across restarts.
     */
    private val pickWallpaperLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        val idx = pendingWallpaperDesktopIdx
        pendingWallpaperDesktopIdx = -1
        if (uri == null || idx < 0) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        DesktopWallpaperStore.setSource(idx, WallpaperSource.Uri(uri.toString()))
    }

    /** Reacts when the glasses are plugged in or out while the panel is open. */
    private val displayListener = object : DisplayManager.DisplayListener {
        // The display-mode probe makes the glasses drop off and come back on
        // purpose. Reacting to that would tear the workspace down, close the USB
        // session with it, and leave the probe unable to put the panel back — so
        // while it runs, the churn is ignored and one sync follows at the end.
        override fun onDisplayAdded(displayId: Int) = syncUnlessProbing()
        override fun onDisplayRemoved(displayId: Int) = syncUnlessProbing()
        override fun onDisplayChanged(displayId: Int) = syncUnlessProbing()

        private fun syncUnlessProbing() {
            if (com.uxspace.spatial.DisplayModeProbe.running) return
            syncGlasses()
            // A display that changed mode without changing identity keeps its
            // Presentation, so syncGlasses does nothing — but the mode it is now
            // in may not be the one the panel shows.
            workspace?.onDisplayChanged()
        }
    }

    /** Re-evaluates whether any physical keyboard is attached whenever the input
     *  device set changes. The HotkeyMonitor in the shell-uid helper is gated on
     *  the result — no keyboard means we don't open any /dev/input/event* nodes. */
    private val keyboardPresenceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshKeyboardPresence()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshKeyboardPresence()
        override fun onInputDeviceChanged(deviceId: Int) = refreshKeyboardPresence()
    }

    private fun inputManager(): InputManager = getSystemService(InputManager::class.java)

    /**
     * Scan every attached input device for a real physical keyboard and tell
     * [PrivilegedService] whether to keep the global hotkey spy alive.
     *
     * Naive checks (sources & SOURCE_KEYBOARD, keyboardType == ALPHABETIC) match
     * too aggressively: Android's "Virtual" soft keyboard (id=-1) and HID combo
     * mouse-receivers (e.g. Logitech "MX Anywhere 2S Keyboard") both advertise
     * ALPHABETIC even though neither has A-Z keys. Filter them out with
     *
     *   - skip [InputDevice.isVirtual] (kills the "Virtual" keyboard)
     *   - require [InputDevice.hasKeys] to return true for `KEYCODE_A` (kills the
     *     receivers whose only "keyboard" surface is media keys)
     *
     * Done as a full scan rather than tracking individual add/remove flips
     * because a single device can advertise multiple sources and the listener
     * can fire in any order.
     */
    private fun refreshKeyboardPresence() {
        val current = mutableSetOf<Int>()
        var anyMouse = false
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val name = dev.name
            if (dev.isVirtual) {
                Log.d("UxSpace/Main", "kb scan: skip virtual id=$id name='$name'")
                continue
            }
            // Track real mice so the monitor stays alive for the raw-evdev mouse
            // delta path even when no keyboard is attached.
            if ((dev.sources and InputDevice.SOURCE_MOUSE) != 0) {
                Log.i("UxSpace/Main", "mouse present: id=$id name='$name'")
                anyMouse = true
            }
            if ((dev.sources and InputDevice.SOURCE_KEYBOARD) == 0) continue
            if (dev.keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                Log.d("UxSpace/Main", "kb scan: skip non-alphabetic id=$id name='$name'")
                continue
            }
            // Wireless mice (Logitech "MX Anywhere 2S Keyboard" etc.) expose a
            // media-keys HID interface that Android classifies as ALPHABETIC and
            // even claims KEYCODE_A — but the device's primary identity is a
            // mouse. Real keyboards never advertise SOURCE_MOUSE.
            if ((dev.sources and InputDevice.SOURCE_MOUSE) != 0) {
                Log.d(
                    "UxSpace/Main",
                    "kb scan: skip mouse-combo id=$id name='$name' (sources=0x${
                        dev.sources.toString(16)
                    })",
                )
                continue
            }
            val hasA = dev.hasKeys(KeyEvent.KEYCODE_A)
            if (hasA.isEmpty() || !hasA[0]) {
                Log.d(
                    "UxSpace/Main",
                    "kb scan: skip no-KEYCODE_A id=$id name='$name' (combo HID, not a real keyboard)",
                )
                continue
            }
            Log.i("UxSpace/Main", "keyboard present: id=$id name='$name'")
            current.add(id)
        }
        PrivilegedService.setHotkeyMonitoringEnabled(current.isNotEmpty() || anyMouse)

        // Proactive glasses-USB rescan around keyboard-connect events. The first
        // scan after process start is the baseline — only later adds count.
        // Catches the Samsung quirk where pairing a BT keyboard wedges the
        // Carina endpoint; rebinding ~1.5s later (after the BT-stack USB churn
        // peaks) usually resurrects pose flow before the user sees a drop.
        if (!firstKeyboardScan) {
            val freshAdds = current - lastKnownKeyboardIds
            if (freshAdds.isNotEmpty() && WorkspaceController.isRunning) {
                Log.i(
                    "UxSpace/Main",
                    "keyboard add (ids=$freshAdds) — scheduling glasses USB rescan in ${KEYBOARD_CONNECT_RESCAN_MS}ms",
                )
                pendingKeyboardRescan?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable {
                    if (!WorkspaceController.isRunning) return@Runnable
                    Log.i(
                        "UxSpace/Main",
                        "proactive rescanGlassesUsb (post-keyboard-connect)",
                    )
                    PrivilegedService.rescanGlassesUsb()
                }
                pendingKeyboardRescan = r
                mainHandler.postDelayed(r, KEYBOARD_CONNECT_RESCAN_MS)
            }
        }
        firstKeyboardScan = false
        lastKnownKeyboardIds = current
    }

    /** First-scan-after-onCreate sentinel: don't fire a proactive rescan for a keyboard
     *  that was already attached when the app launched — only for *new* attaches. */
    private var firstKeyboardScan = true
    private var lastKnownKeyboardIds: Set<Int> = emptySet()
    private var pendingKeyboardRescan: Runnable? = null

    /**
     * Re-checks for the glasses whenever the helper's state moves.
     *
     * The workspace needs the helper for its trusted virtual displays, and the
     * helper takes seconds to come up — longer if it has to bootstrap itself
     * over ADB. If the glasses were already attached when the app started, the
     * one sync that ran happened before the helper was ready and nothing ever
     * looked again: the glasses stayed dark until something else moved.
     */
    private val privilegeListener: () -> Unit = {
        runOnUiThread {
            renderStatus()
            if (PrivilegedService.state == State.READY) {
                // A stand-in panel needs the helper, and the request for one
                // almost always arrives before it is up.
                applyStandIn()
                if (workspace == null) {
                    Log.i("UxSpace/Main", "helper became ready — looking for the glasses again")
                    syncGlasses()
                }
            }
        }
    }

    /**
     * Result-launcher for POST_NOTIFICATIONS (API 33+). The notification path is the
     * primary pairing UX; if the user denies, the form below the wizard still works as a
     * fallback so the activity ignores the result.
     */
    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* ignored — the form fallback works without notifications */ }

    /**
     * Result-launcher for RECORD_AUDIO. Granted once at first launch so the OS doesn't
     * re-prompt every time an app launched into the workspace tries to use the mic.
     */
    private val requestMicrophonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* ignored — launched apps will see the system prompt themselves if denied */ }

    /**
     * Result-launcher for the video-library permission, which the 360° player needs to
     * list the phone's own files. Denying it leaves the built-in demo clips, so the
     * result is not acted on.
     */
    private val requestVideoPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* ignored — the demo clips play without it */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Finds out, on a thread of its own, whether this machine is one where
        // splitting a library listing across cores pays. It is not, on the
        // hardware this was written for — but that is a measurement rather than
        // an assumption, so a faster phone gets to disagree with it. Returns
        // immediately; nothing waits for the answer.
        com.uxspace.glasses.NativeGlasses.libraryCalibrate()
        registerReceiver(powerStateReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        })
        // DO NOT add FLAG_NOT_FOCUSABLE here, and do NOT make this window hold input
        // focus by any other means (e.g. Pointer Capture). This activity sits on
        // display 0; the workspace + launched apps live on secondary/glasses displays.
        // The flag was originally added to stop a trackpad tap from flipping the
        // top-focused display to 0 (which made Samsung One UI's GameBooster pause the
        // launched app on its secondary display and tear down its input channel). But
        // holding/denying focus here breaks three things, so the flag is OFF and the
        // window stays focusable:
        //   1. Secondary-display apps — if THIS window takes input focus, display 0
        //      becomes top-focused, the app's secondary display loses focus, and
        //      GameBooster pauses it. (We now feed launched apps via *injected* input
        //      on trusted displays, not focus-based dispatch, so a momentary tap-flip
        //      no longer kills them — but a window that *holds* focus still would.)
        //   2. Input/ANR — the flag blocks mouse/keyboard dispatch, causing
        //      "Application does not have a focused window" ANRs when a BT mouse is up.
        //   3. Pseudo-root bootstrap — the privileged helper is launched via the
        //      wireless-debugging pairing flow (docs/PRIVILEGE.md); the in-app
        //      pairing-code field needs keyboard focus, which the flag starves.
        // The mouse-roaming problem the flag/Pointer-Capture would "solve" is instead
        // handled WITHOUT focus, by EVIOCGRAB in the privileged helper (PrivilegedServer
        // .HotkeyMonitor) — the only approach compatible with all three constraints.
        // window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Hide the Android system pointer while it's anywhere over our window.
        // The workspace cursor (rendered in the glasses) is the only cursor the
        // user looks at; the on-phone pointer is just noise once raw-evdev mouse
        // deltas drive the workspace from PrivilegedService.mouseDeltaHandler.
        window.decorView.pointerIcon =
            android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL)

        // Sticky-immersive fullscreen — hide the status bar and navigation /
        // gesture bar. Two reasons:
        //  1. The mouse cursor riding past the top or bottom edge used to land
        //     clicks on system_server's status bar / Samsung gesture pill (those
        //     surfaces ignore FLAG_NOT_FOCUSABLE etc. because they aren't owned
        //     by our window). Now the area is ours and our event consumer eats
        //     the clicks before they go anywhere.
        //  2. The trackpad already takes the whole visible area; no reason to
        //     give up screen real estate to system chrome the user isn't looking
        //     at (they're looking at the glasses).
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )

        binding.setupButton.setOnClickListener { onSetupAction() }
        binding.viewModeButton.setOnClickListener { toggleViewMode() }
        // Long-press = full glasses reconnect (helper + display + head tracking), a heavier
        // recovery than the tap's DOF-only retry.
        binding.viewModeButton.setOnLongClickListener { attemptGlassesReconnect(); true }
        // The in-view toolbar's DOF-retry button routes here too, so both report success /
        // failure the same way. (WorkspacePresentation no longer owns this hook.)
        WorkspaceController.retryHeadTracking = { mainHandler.post { attemptReconnectDof() } }
        // Only the shell-uid helper can move the display's mode; a window's own
        // preference is a request the display service may ignore, and on the
        // glasses it does.
        WorkspaceController.requestDisplayModeHook = { displayId, width, height, refreshRate ->
            PrivilegedService.setPreferredDisplayMode(displayId, width, height, refreshRate)
        }
        // Tap = one-shot screenshot; long-press = start/stop frame-sequence recording.
        binding.captureButton.setOnClickListener { onSnapshot() }
        binding.captureButton.setOnLongClickListener {
            if (WorkspaceController.isRunning) {
                val on = WorkspaceController.toggleRecording()
                Toast.makeText(
                    this,
                    if (on) "Recording started" else "Recording stopped",
                    Toast.LENGTH_SHORT,
                ).show()
                true
            } else {
                Toast.makeText(this, R.string.waiting_for_glasses, Toast.LENGTH_SHORT).show()
                false
            }
        }
        // Keep the capture button's icon in sync with recording state, whichever toolbar
        // toggled it (phone long-press or the in-view capture button).
        WorkspaceController.addRecordingListener(recordingListener)
        renderCaptureButton(WorkspaceController.isRecording)
        binding.layoutButton.setOnClickListener {
            // The button is grayed and isEnabled=false in PINNED via renderToolbarStates,
            // but isEnabled toggling alone doesn't block click in all paths — keep the
            // mode check as a belt-and-braces guard.
            if (WorkspaceController.currentViewMode == WorkspaceRenderer.ViewMode.PINNED) return@setOnClickListener
            val next = WorkspaceController.cycleLayout()
            Toast.makeText(this, "Layout: ${next.displayName}", Toast.LENGTH_SHORT).show()
        }
        binding.screenHeightButton.setOnClickListener {
            val percent = (WorkspaceController.cycleScreenBand() * 100).toInt()
            Toast.makeText(this, "Zoom $percent%", Toast.LENGTH_SHORT).show()
        }
        wirePlaybackControls()
        watchPlaybackForTheRemote()
        binding.alignHorizonButton.setOnClickListener {
            Log.i("UxSpace/Main", "alignHorizon click: running=${WorkspaceController.isRunning}")
            if (WorkspaceController.isRunning) {
                WorkspaceController.alignVerticalToHead()
            } else {
                Toast.makeText(this, "Connect glasses first", Toast.LENGTH_SHORT).show()
            }
        }
        WorkspaceController.addZoomListener(zoomHudListener)
        binding.keyboardButton.setOnClickListener { toggleKeyboard() }
        // Long-press to jump to Accessibility settings — the auto-keyboard feature
        // needs the UxSpaceAccessibilityService toggled on there.
        binding.keyboardButton.setOnLongClickListener {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this, "Enable UxSpace under Accessibility", Toast.LENGTH_LONG,
            ).show()
            true
        }
        renderViewModeButton()
        renderToolbarStates()
        // DOF flips async from the head-pose thread; viewMode flips from any toggle path.
        // Both must refresh the lock + layout buttons' enabled/alpha. Hop to main since
        // these listeners can fire on any thread.
        WorkspaceController.addDofListener { mainHandler.post { renderToolbarStates() } }
        WorkspaceController.addViewModeListener {
            mainHandler.post {
                renderViewModeButton()
                renderToolbarStates()
            }
        }

        binding.trackpad.onMove = { dx, dy -> WorkspaceController.moveCursor(dx, dy) }
        binding.trackpad.onTap = { WorkspaceController.click() }
        binding.trackpad.onTwoFingerDrag = { dx, dy ->
            WorkspaceController.twoFingerDrag(dx, dy)
        }
        binding.trackpad.onZoom = { scale -> WorkspaceController.pinch(scale) }
        binding.trackpad.onDragStart = { WorkspaceController.beginDrag() }
        binding.trackpad.onDragEnd = { WorkspaceController.endDrag() }
        binding.trackpad.onDragCancel = { WorkspaceController.cancelDrag() }
        binding.trackpad.onLongPress = { WorkspaceController.longPress() }
        // Cursor motion + clicks come from the privileged helper's raw-evdev path
        // (PrivilegedService.mouseDeltaHandler); only the wheel still routes through
        // dispatchGenericMotionEvent below. Pointer Capture would also give raw,
        // unclamped deltas — but it requires this window to HOLD input focus, which is
        // forbidden here (it pauses secondary-display apps via GameBooster, ANRs the
        // BT mouse, and starves the pseudo-root pairing field; see the onCreate note).
        // EVIOCGRAB in the helper achieves the same "system never sees the mouse"
        // without focus, so it is the path we use — Pointer Capture is NOT an option.

        WorkspaceController.pickWallpaperFromDevice = { desktopIdx ->
            pendingWallpaperDesktopIdx = desktopIdx
            // PickVisualMedia is the modern, permission-less path for picking images
            // (Android 13+; gracefully degrades to a system picker on older OS).
            pickWallpaperLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        }
        WorkspaceController.openSoundOutputPicker = {
            // Settings.Panel.ACTION_VOLUME is the documented "small panel" intent —
            // on Android 11+ it shows the per-stream volume sliders and the system's
            // output-device picker. Activity-context required; the panel can't host
            // it from inside a Presentation.
            runCatching {
                startActivity(
                    Intent(android.provider.Settings.Panel.ACTION_VOLUME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        // Forward IME keystrokes into the workspace drawer's search field while the drawer
        // is open, or into a focused text field on a launched app's virtual display
        // (detected by UxSpaceAccessibilityService). The drawer / virtual displays can't
        // host an IME, so the phone-side keyboard field is the only practical input path.
        binding.keyboardField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val current = s?.toString().orEmpty()
                when {
                    WorkspaceController.isDrawerOpen ->
                        WorkspaceController.setDrawerSearchQuery(current)
                    focusedAppDisplayId >= 0 ->
                        forwardKeyboardDelta(focusedAppDisplayId, lastKeyboardText, current)
                }
                lastKeyboardText = current
            }
        })

        // Accessibility service callbacks — opens / closes the phone keyboard when a
        // text field gains / loses focus on one of our virtual displays.
        WorkspaceController.onAppTextFieldFocused = { displayId ->
            mainHandler.post {
                focusedAppDisplayId = displayId
                showKeyboard()
            }
        }
        WorkspaceController.onAppTextFieldUnfocused = { displayId ->
            mainHandler.post {
                if (focusedAppDisplayId == displayId) {
                    focusedAppDisplayId = -1
                    hideKeyboard()
                }
            }
        }

        // Keep the panel resumed during a session, so re-showing the workspace after a
        // glasses blip happens from a live window.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        PrivilegedService.addListener(privilegeListener)
        // Watch for the glasses the whole time the panel exists — not just while resumed.
        displayManager().registerDisplayListener(displayListener, mainHandler)
        // Gate the shell-uid hotkey monitor on physical-keyboard presence — when no
        // keyboard is attached, the helper opens no /dev/input/event* nodes at all.
        // BT/USB keyboards arrive as InputDevice add events on this listener.
        inputManager().registerInputDeviceListener(keyboardPresenceListener, mainHandler)
        refreshKeyboardPresence()
        requestNotificationPermissionIfNeeded()
        requestMicrophonePermissionIfNeeded()
        requestVideoPermissionIfNeeded()
        renderStatus()
        playIfPanorama(intent)
        applyDebugOverrides(intent)
        runDebugProbeIfRequested(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermission.launch(perm)
        }
    }

    private fun requestMicrophonePermissionIfNeeded() {
        val perm = Manifest.permission.RECORD_AUDIO
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            requestMicrophonePermission.launch(perm)
        }
    }

    /**
     * Plays a video handed to UxSpace by another app on the 360° sphere.
     *
     * The frame packing is guessed from the file — see
     * [com.uxspace.spatial.PanoramaCatalogue.detectLayout] — unless the sender
     * declares it in [EXTRA_PANORAMA_LAYOUT]. Either can be corrected from the
     * settings panel afterwards.
     *
     * If the workspace is not up yet the request is still made: the layer holds it
     * until the renderer has a surface for the decoder to write into.
     */
    /**
     * Applies the debug-only overrides an intent carries. Release builds ignore
     * them entirely.
     */
    private fun applyDebugOverrides(intent: Intent) {
        if (!BuildConfig.DEBUG) return
        intent.getIntExtra(EXTRA_SIMULATED_MOTION, -1).takeIf { it in 0..2 }?.let {
            Log.i("UxSpace/Main", "debug: simulating a head that is ${
                when (it) { 1 -> "turning"; 2 -> "turning then stopping"; else -> "still" }
            }")
            WorkspaceController.simulatedHeadMotion = it
        }
        intent.getIntExtra(EXTRA_SIMULATE_GLASSES, -1).takeIf { it in 0..2 }?.let { mode ->
            requestedStandIn = mode
            applyStandIn()
        }
        intent.getStringExtra(EXTRA_CAPTURE_TO)?.let { name ->
            // A file name, not a path. An app may not write to the root of the
            // shared storage on any Android this runs on, and a capture that
            // fails on permissions looks exactly like a renderer that drew
            // nothing — which cost a diagnosis. Its own external files
            // directory it always owns, and adb can still pull from there.
            val into = java.io.File(getExternalFilesDir(null), java.io.File(name).name)
            // Retried, for the same reason the stand-in is: the panel has to
            // exist, the workspace has to have been launched onto it, and a
            // frame has to have been drawn, and those finish in an order that
            // depends on how long the helper took.
            captureWhenDrawn(into, 0)
        }
        // Only for a projection change with no file behind it — switching what
        // is already playing. When a file is being opened, the projection rides
        // in its source instead; see [playIfPanorama].
        if (intent.action != Intent.ACTION_VIEW) {
            intent.getIntExtra(EXTRA_PANORAMA_PROJECTION, -1).takeIf { it in 0..3 }?.let {
                Log.i("UxSpace/Main", "debug: projection $it")
                WorkspaceController.setPanoramaProjection(it)
            }
        }
        intent.getIntExtra(EXTRA_DISPLAY_MODE, -1).takeIf { it > 0 }?.let {
            Log.i("UxSpace/Main", "debug: display mode 0x%02X".format(it))
            com.uxspace.glasses.NativeGlasses.setDisplayMode(it)
        }
        if (intent.getBooleanExtra(EXTRA_RECENTRE, false)) {
            Log.i("UxSpace/Main", "debug: recentre")
            WorkspaceController.alignVerticalToHead()
        }
        if (intent.hasExtra(EXTRA_STEREO)) {
            val stereo = intent.getBooleanExtra(EXTRA_STEREO, false)
            Log.i("UxSpace/Main", "debug: stereo $stereo")
            WorkspaceController.setStereo(stereo)
        }
    }

    /**
     * The playback bar: transport on one row, the spatial controls on the next.
     *
     * The split is the design. Rewind, play and forward are what anybody
     * reaches for and they behave as they do everywhere. The rest exist only
     * because the picture is wrapped round somebody's head, and each answers a
     * question that a flat player never has to ask: is this two pictures or
     * one, how much world does it cover, and — the two that get used most —
     * where is the front of it and which way is up.
     *
     * All of it runs while the glasses show the film, which is the point: the
     * phone stays in the hand as the remote for something nobody else can see.
     */
    private fun wirePlaybackControls() {
        binding.playPauseButton.setOnClickListener {
            WorkspaceController.togglePanoramaPlayback()
            renderPlaybackBar()
        }
        // The way out. Until now the only one was a "Stop" pill buried in the
        // settings panel on the glasses, which is a poor place for it: someone
        // who wants out of a 360° film wants out now, and the phone is the
        // thing already in their hand.
        binding.closePanoramaButton.setOnClickListener { WorkspaceController.closePanorama() }
        binding.rewindButton.setOnClickListener { WorkspaceController.seekPanorama(-SEEK_STEP_MS) }
        binding.forwardButton.setOnClickListener { WorkspaceController.seekPanorama(SEEK_STEP_MS) }
        // Held down, seeking repeats — ten seconds a tap is right for finding a
        // scene and tedious for crossing a film.
        binding.rewindButton.setOnLongClickListener { repeatSeek(-SEEK_STEP_LONG_MS); true }
        binding.forwardButton.setOnLongClickListener { repeatSeek(SEEK_STEP_LONG_MS); true }

        binding.stereoButton.setOnClickListener { cyclePacking() }
        binding.projectionButton.setOnClickListener { cycleProjection() }

        binding.recentreButton.setOnClickListener {
            // Brings the front of the picture round to where the head is now.
            // The one control a wearer reaches for constantly, because a sphere
            // is world-fixed and a person turns round.
            WorkspaceController.recentrePanorama()
            Toast.makeText(this, "Centred on where you are looking", Toast.LENGTH_SHORT).show()
        }
        binding.levelSphereButton.setOnClickListener {
            // Levels the horizon without touching the heading. Footage shot on
            // a tripod that was not quite level arrives with the world tilted,
            // and living with it is genuinely unpleasant.
            WorkspaceController.alignVerticalToHead()
            Toast.makeText(this, "Horizon levelled", Toast.LENGTH_SHORT).show()
        }

        binding.playbackScrub.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    bar: android.widget.SeekBar,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (fromUser) binding.playbackPosition.text = formatTime(progress)
                }

                override fun onStartTrackingTouch(bar: android.widget.SeekBar) {
                    scrubbing = true
                }

                override fun onStopTrackingTouch(bar: android.widget.SeekBar) {
                    scrubbing = false
                    WorkspaceController.seekPanoramaTo(bar.progress)
                }
            },
        )

        WorkspaceController.addPanoramaListener { runOnUiThread { renderPlaybackBar() } }
    }

    /** Ten seconds a tap; a minute while held. */
    private val SEEK_STEP_MS = 10_000
    private val SEEK_STEP_LONG_MS = 60_000

    /** True while a finger is on the scrub bar, so the ticker leaves it alone. */
    private var scrubbing = false

    private fun repeatSeek(deltaMs: Int) {
        WorkspaceController.seekPanorama(deltaMs)
        renderPlaybackBar()
    }

    /**
     * Steps through the packings the file could plausibly be.
     *
     * Not a two-state 2D/3D switch, because "3D" is not one thing: a frame can
     * hold its two eyes side by side, one above the other, interleaved by row,
     * or separated by colour, and which it is cannot always be told from the
     * file. The detection is usually right and this is what to do when it is
     * not — one button, cycling, with the current answer named as it goes.
     */
    private fun cyclePacking() {
        val order = listOf(
            NativeGlasses.PANO_MONO,
            NativeGlasses.PANO_OVER_UNDER,
            NativeGlasses.PANO_SIDE_BY_SIDE,
            NativeGlasses.PANO_ROW_INTERLEAVED,
            NativeGlasses.PANO_ANAGLYPH,
        )
        val next = order[(order.indexOf(WorkspaceController.panoramaStereoLayout) + 1) % order.size]
        WorkspaceController.setPanoramaStereoLayout(next)
        Toast.makeText(
            this,
            com.uxspace.spatial.PanoramaCatalogue.layoutLabel(next),
            Toast.LENGTH_SHORT,
        ).show()
        renderPlaybackBar()
    }

    /** Steps through how much world the picture covers. */
    private fun cycleProjection() {
        val order = listOf(
            NativeGlasses.PANO_EQUIRECT_360,
            NativeGlasses.PANO_EQUIRECT_180,
            NativeGlasses.PANO_FLAT,
            NativeGlasses.PANO_CUBEMAP,
        )
        val next = order[(order.indexOf(WorkspaceController.panoramaProjection) + 1) % order.size]
        WorkspaceController.setPanoramaProjection(next)
        Toast.makeText(
            this,
            com.uxspace.spatial.PanoramaCatalogue.projectionLabel(next),
            Toast.LENGTH_SHORT,
        ).show()
        renderPlaybackBar()
    }

    /**
     * Shows the bar while something is playing, and keeps it honest.
     *
     * The title says what was concluded about the file as well as its name,
     * because that is the thing most likely to be wrong and the thing the
     * buttons beside it exist to correct. Being told "360° 3D over-under" and
     * seeing something flat is a complete instruction for what to press.
     */
    private fun renderPlaybackBar() {
        val playing = WorkspaceController.panoramaStatus
        val visible = playing == com.uxspace.spatial.PanoramaLayer.Status.PLAYING ||
            playing == com.uxspace.spatial.PanoramaLayer.Status.PAUSED
        binding.playbackBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            stopPlaybackTicker()
            return
        }

        binding.playPauseButton.setImageResource(
            if (playing == com.uxspace.spatial.PanoramaLayer.Status.PLAYING) {
                R.drawable.ic_pause
            } else {
                R.drawable.ic_play
            },
        )
        val projection =
            com.uxspace.spatial.PanoramaCatalogue.projectionLabel(WorkspaceController.panoramaProjection)
        val packing =
            com.uxspace.spatial.PanoramaCatalogue.layoutLabel(WorkspaceController.panoramaStereoLayout)
        val origin = WorkspaceController.panoramaStereoLayoutOrigin
        binding.playbackTitle.text = listOfNotNull(
            WorkspaceController.panoramaLabel,
            "$projection · $packing ($origin)",
        ).joinToString(" · ")

        val duration = WorkspaceController.panoramaDurationMs
        val position = WorkspaceController.panoramaPositionMs
        binding.playbackDuration.text = if (duration > 0) formatTime(duration) else "–"
        if (duration > 0) {
            binding.playbackScrub.max = duration
            if (!scrubbing && position >= 0) {
                binding.playbackScrub.progress = position
                binding.playbackPosition.text = formatTime(position)
            }
        }
        startPlaybackTicker()
    }

    /**
     * Asks the player where it is, once a second, and only while the bar is on
     * screen.
     *
     * A second is the right rate for a clock that shows whole seconds, and
     * anything faster is a redraw nobody can see. It stops the moment the bar
     * does, because polling a player nobody is watching is exactly the sort of
     * thing that quietly costs a phone its battery.
     */
    private fun startPlaybackTicker() {
        if (playbackTicker != null) return
        playbackTicker = object : Runnable {
            override fun run() {
                WorkspaceController.refreshPanoramaPosition()
                renderPlaybackBar()
                mainHandler.postDelayed(this, 1000L)
            }
        }.also { mainHandler.postDelayed(it, 1000L) }
    }

    private fun stopPlaybackTicker() {
        playbackTicker?.let(mainHandler::removeCallbacks)
        playbackTicker = null
    }

    private var playbackTicker: Runnable? = null

    private fun formatTime(ms: Int): String {
        val total = ms / 1000
        val minutes = total / 60
        val seconds = total % 60
        return if (minutes >= 60) {
            "%d:%02d:%02d".format(minutes / 60, minutes % 60, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    private fun runDebugProbeIfRequested(intent: Intent) {
        if (!BuildConfig.DEBUG) return
        if (!intent.getBooleanExtra(EXTRA_PROBE_DISPLAY_MODES, false)) return
        Log.i("UxSpace/Main", "starting the display-mode probe")
        com.uxspace.spatial.DisplayModeProbe.run(this) {
            // One sync at the end, for the display churn that was ignored while
            // the probe was running.
            mainHandler.post { syncGlasses() }
        }
    }

    private fun playIfPanorama(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val guessed = com.uxspace.spatial.PanoramaCatalogue.sourceFor(this, uri)
        // A sender that knows how the frame is packed can say so, which beats
        // guessing from the file name — nothing in Android's media APIs exposes
        // the `st3d` box the packing is actually recorded in.
        val declared = intent.getIntExtra(EXTRA_PANORAMA_LAYOUT, -1)
        // The projection belongs in the source, not in a separate call to the
        // controller. Setting it on the side looked like it worked and did not:
        // starting playback applies the source's own projection afterwards and
        // overwrites whatever was asked for, so a file forced to a cube map
        // played as a flat screen with no complaint from anything.
        val declaredProjection = intent.getIntExtra(EXTRA_PANORAMA_PROJECTION, -1)
        val source = guessed.copy(
            projection = if (declaredProjection in 0..3) {
                declaredProjection
            } else {
                guessed.projection
            },
            layout = if (declared in 0..4) declared else guessed.layout,
            swapEyes = intent.getBooleanExtra(EXTRA_SWAP_EYES, guessed.swapEyes),
            anaglyphPair = intent.getIntExtra(EXTRA_ANAGLYPH_PAIR, -1)
                .takeIf { it in 0..2 } ?: guessed.anaglyphPair,
        )
        Log.i(
            "UxSpace/Main",
            "playing ${source.label} as ${
                com.uxspace.spatial.PanoramaCatalogue.projectionLabel(source.projection)
            } ${com.uxspace.spatial.PanoramaCatalogue.layoutLabel(source.layout)}",
        )
        WorkspaceController.openPanorama(source)
    }

    private fun requestVideoPermissionIfNeeded() {
        val perm = com.uxspace.spatial.PanoramaCatalogue.readPermission
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            requestVideoPermission.launch(perm)
        }
    }

    /**
     * Delivered when the glasses are connected while UxSpace is already running. Receiving the
     * attach intent also grants USB access; [syncGlasses] then shows the workspace if it is
     * not already up. It must NOT tear down a running workspace first — doing so spun up a
     * second [WorkspacePresentation], and its [HeadTracking][com.uxspace.glasses.HeadTracking]
     * raced the first over the native SDK handle, crashing the process.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        playIfPanorama(intent)
        applyDebugOverrides(intent)
        runDebugProbeIfRequested(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val dev = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(UsbManager.EXTRA_DEVICE)
            Log.i(
                "UxSpace/Main",
                "USB_DEVICE_ATTACHED vid=0x${"%04x".format(dev?.vendorId ?: 0)} " +
                    "pid=0x${"%04x".format(dev?.productId ?: 0)} name=${dev?.productName}",
            )
            syncGlasses()
            // A VITURE attach that arrives while DOF is already live is a spurious
            // re-attach (e.g. a sibling USB interface enumerating) — force-restarting
            // then would needlessly tear down a healthy session and re-enter the SDK/USB
            // lifecycle, risking the very races the lifecycle lock now guards. Only act
            // when tracking is NOT currently streaming.
            if (!WorkspaceController.headTrackingActive) {
                // VITURE attach → force-restart: the post-rescan attach comes through here
                // with the prior SDK session bound to a USB device the kernel just unbound,
                // so a plain retry would early-out on started=true. Non-VITURE attaches just
                // need the cheap retry (covers the DisplayPort-before-IMU enumeration race).
                if (dev?.vendorId == VITURE_VENDOR_ID) workspace?.restartHeadTracking()
                else workspace?.retryHeadTracking()
            } else {
                Log.i("UxSpace/Main", "USB attach ignored — head tracking already live")
            }
        }
    }

    private fun toggleViewMode() {
        // DOF down → this button is the reconnect affordance (tap = retry DOF; long-press =
        // full glasses reconnect). Always reachable here on the phone control panel and
        // mirrored by the in-view toolbar's DOF-retry button.
        if (!WorkspaceController.headTrackingActive) {
            attemptReconnectDof()
            return
        }
        val next = when (WorkspaceController.currentViewMode) {
            WorkspaceRenderer.ViewMode.PINNED -> WorkspaceRenderer.ViewMode.FREE
            WorkspaceRenderer.ViewMode.FREE -> WorkspaceRenderer.ViewMode.PINNED
        }
        WorkspaceController.setViewMode(next)
        renderViewModeButton()
    }

    /** Pending DOF-reconnect outcome check; replaced on each new attempt. */
    private val dofReconnectOutcome = Runnable {
        if (WorkspaceController.headTrackingActive) {
            Toast.makeText(this, "Head tracking connected", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Head tracking reconnect failed — try unplugging and replugging the glasses",
                Toast.LENGTH_LONG,
            ).show()
            WorkspaceController.announceInView("Head tracking unavailable", 4_000L)
        }
    }

    /**
     * Retry head tracking (tap on the reconnect button). Full SDK + USB restart, then
     * report the outcome: if no pose stream has come up within [DOF_RECONNECT_TIMEOUT_MS]
     * we toast that the reconnect failed. Recovers a tracker that connected but never
     * produced a pose (LIBUSB_ERROR_NO_DEVICE, Carina VIO not converging, …).
     */
    private fun attemptReconnectDof() {
        if (WorkspaceController.headTrackingActive) return
        val pres = workspace
        if (pres == null) {
            Toast.makeText(this, "No glasses connected", Toast.LENGTH_SHORT).show()
            return
        }
        Log.i("UxSpace/Main", "attemptReconnectDof: restarting head tracking")
        Toast.makeText(this, "Reconnecting head tracking…", Toast.LENGTH_SHORT).show()
        WorkspaceController.announceInView("Reconnecting head tracking…", DOF_RECONNECT_TIMEOUT_MS)
        pres.restartHeadTracking()
        mainHandler.removeCallbacks(dofReconnectOutcome)
        mainHandler.postDelayed(dofReconnectOutcome, DOF_RECONNECT_TIMEOUT_MS)
    }

    /**
     * Long-press on the reconnect button: a full glasses reconnect — re-bootstrap the
     * shell-uid helper (recovers a dead binder, which otherwise blocks the desktop's
     * trusted VirtualDisplay), re-claim the glasses display / rebuild the workspace
     * Presentation, then restart head tracking. The heavier hammer for when the desktop
     * itself didn't come up, not just DOF.
     */
    private fun attemptGlassesReconnect() {
        Log.i("UxSpace/Main", "attemptGlassesReconnect: helper + display + head tracking")
        Toast.makeText(this, "Reconnecting glasses…", Toast.LENGTH_SHORT).show()
        WorkspaceController.announceInView("Reconnecting glasses…", DOF_RECONNECT_TIMEOUT_MS)
        PrivilegedService.ensureRunning()
        syncGlasses()
        workspace?.restartHeadTracking()
        mainHandler.removeCallbacks(dofReconnectOutcome)
        mainHandler.postDelayed(dofReconnectOutcome, DOF_RECONNECT_TIMEOUT_MS)
    }

    /**
     * Refresh enabled/alpha of the buttons that depend on DOF availability and view
     * mode. Lock toggle requires DOF (FREE makes no sense without head tracking);
     * Layout button only does something in FREE (PINNED forces SINGLE). Called from
     * the WorkspaceController listeners and on resume.
     */
    private fun renderToolbarStates() {
        val free = WorkspaceController.currentViewMode == WorkspaceRenderer.ViewMode.FREE
        // viewModeButton is always actionable: lock/unlock toggle when DOF is live, a
        // reconnect button when it is down — so it is never grayed out (the icon, set in
        // renderViewModeButton, signals which role it is in).
        binding.viewModeButton.isEnabled = true
        binding.viewModeButton.alpha = 1f
        renderViewModeButton()
        binding.layoutButton.isEnabled = free
        binding.layoutButton.alpha = if (free) 1f else DISABLED_ALPHA
    }

    private fun renderViewModeButton() {
        binding.viewModeButton.setImageResource(
            when {
                !WorkspaceController.headTrackingActive -> R.drawable.ic_dof_retry
                WorkspaceController.currentViewMode == WorkspaceRenderer.ViewMode.PINNED -> R.drawable.ic_pin
                else -> R.drawable.ic_pin_off
            },
        )
    }

    /** Tap on the capture button → save one screenshot of the current workspace frame. */
    private fun onSnapshot() {
        if (!WorkspaceController.isRunning) {
            Toast.makeText(this, R.string.waiting_for_glasses, Toast.LENGTH_SHORT).show()
            return
        }
        WorkspaceController.capture()
        Toast.makeText(this, "Screenshot saved", Toast.LENGTH_SHORT).show()
    }

    /** Recording-state listener — flips the capture button to a red dot while recording. */
    private val recordingListener: (Boolean) -> Unit = { rec ->
        mainHandler.post { renderCaptureButton(rec) }
    }

    private fun renderCaptureButton(recording: Boolean) {
        binding.captureButton.setImageResource(
            if (recording) R.drawable.ic_record_on else R.drawable.ic_capture,
        )
    }

    /** Show or hide the system keyboard. Keystroke routing into the focused app is M4. */
    private fun toggleKeyboard() {
        if (binding.keyboardField.visibility == View.VISIBLE) hideKeyboard()
        else showKeyboard()
    }

    /** Bring up the phone IME and focus the hidden keyboardField. Idempotent. */
    private fun showKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        val field = binding.keyboardField
        if (field.visibility != View.VISIBLE) field.visibility = View.VISIBLE
        // Clear before showing so the delta tracking starts from empty; if the user
        // had been typing a draft we'd otherwise re-send the whole thing as new keys.
        if (field.text.isNotEmpty()) {
            field.text.clear()
            lastKeyboardText = ""
        }
        field.requestFocus()
        imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Hide the phone IME and clear keyboardField state. Idempotent. */
    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        val field = binding.keyboardField
        imm.hideSoftInputFromWindow(field.windowToken, 0)
        field.visibility = View.GONE
        field.text.clear()
        lastKeyboardText = ""
    }

    /**
     * Forward the delta between [old] and [new] keyboardField text into the focused
     * app on [displayId] — backspaces for any characters removed, then the new tail
     * via `input text`. Lets a phone-side IME type into an out-of-process app on a
     * virtual display.
     */
    private fun forwardKeyboardDelta(displayId: Int, old: String, new: String) {
        val common = old.commonPrefixWith(new).length
        val toDelete = old.length - common
        val toAdd = new.substring(common)
        repeat(toDelete) {
            PrivilegedService.key(displayId, android.view.KeyEvent.KEYCODE_DEL)
        }
        if (toAdd.isNotEmpty()) {
            PrivilegedService.text(displayId, toAdd)
        }
    }

    override fun onResume() {
        super.onResume()
        // Returning from Developer settings or the pairing dialog may have changed things —
        // re-attempt bring-up. Idempotent and no-op once READY.
        PrivilegedService.ensureRunning()
        syncGlasses()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(powerStateReceiver) }
        displayManager().unregisterDisplayListener(displayListener)
        runCatching { inputManager().unregisterInputDeviceListener(keyboardPresenceListener) }
        workspace?.dismiss()
        setWorkspaceServiceRunning(false)
        PrivilegedService.removeListener(privilegeListener)
        WorkspaceController.removeRecordingListener(recordingListener)
        WorkspaceController.removeZoomListener(zoomHudListener)
        if (WorkspaceController.pickWallpaperFromDevice != null) {
            WorkspaceController.pickWallpaperFromDevice = null
        }
        if (WorkspaceController.openSoundOutputPicker != null) {
            WorkspaceController.openSoundOutputPicker = null
        }
        super.onDestroy()
    }

    /** Hide the zoom HUD a short while after the last zoom change. */
    private val hudHideRunnable = Runnable { binding.zoomHud.visibility = View.GONE }

    /** Pops up a "Zoom NN%" HUD on the trackpad whenever the workspace zoom changes. */
    private val zoomHudListener: (Float) -> Unit = { zoom ->
        binding.zoomHud.text = "Zoom ${(zoom * 100).toInt()}%"
        binding.zoomHud.visibility = View.VISIBLE
        binding.zoomHud.removeCallbacks(hudHideRunnable)
        binding.zoomHud.postDelayed(hudHideRunnable, ZOOM_HUD_HIDE_MS)
    }

    /**
     * Re-measures how work should be split whenever the machine may have become
     * a different machine.
     *
     * A phone on a charger and a phone at eight per cent with the battery saver
     * on are not the same computer: they schedule differently and are willing
     * to run at different speeds. So a plan measured under one of them is a
     * statement about that one, and the charger going in is reason enough to
     * ask again.
     *
     * Measured both ways on this hardware, the answer does not actually move —
     * fifty-six nanoseconds an entry on battery against fifty-nine on mains,
     * and four milliseconds to start eight threads either way. That was worth
     * finding out rather than assuming in either direction, and it is why this
     * is cheap insurance rather than a fix for something.
     */
    private val powerStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.i("UxSpace/Main", "power state changed (${intent?.action}) — measuring again")
            com.uxspace.glasses.NativeGlasses.libraryRecalibrate()
        }
    }

    private fun displayManager(): DisplayManager =
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    /** Show the workspace on the glasses while they are connected; refresh the active scene. */
    private fun syncGlasses() {
        val display = GlassesDisplay.find(this)
        // Saves the phone's panel without losing the phone — see [restPhoneScreen].
        restPhoneScreen(display != null)
        if (display != null) {
            val current = workspace
            if (current == null || !current.isShowing) {
                // The workspace belongs to the glasses' display, so it is
                // launched onto it rather than borrowed from this one. The
                // launch is refused for a while after the display appears; the
                // display listener calls back and the next attempt takes.
                com.uxspace.spatial.WorkspaceActivity.show(this, display)
            }
            // Foreground service brackets the glasses session — its onDestroy is the
            // safety net that force-stops launched apps if the activity is taken away
            // without the workspace's own teardown running first.
            setWorkspaceServiceRunning(true)
        } else {
            workspace?.dismiss()
            setWorkspaceServiceRunning(false)
        }
        renderStatus()
    }

    /**
     * Explains a refused workspace, because the platform's own reason for it is
     * unrecognisable.
     *
     * Android throws `InvalidDisplayException` saying "the specified display can
     * not be found" for a display that is plainly there and listed a line
     * earlier in this same log. What it means is in the system log rather than
     * the exception: *"Attempted to add presentation window to a non-suitable
     * display."*
     *
     * The usual cause is the phone driving the glasses as a second desktop
     * rather than as a second screen. In that mode the display carries its own
     * wallpaper, its own notification shade and its own display group, and a
     * [android.app.Presentation] — which is the whole workspace — is refused by
     * design, because the display is not a presentation target any more.
     *
     * Extending is a reasonable thing to want and the workspace does not
     * support it yet. What is not reasonable is failing with a sentence that
     * sends someone looking for a loose cable, so the setting behind it is
     * named here.
     */
    private fun reportDisplayRefused(cause: Exception) {
        // Readable by any app; 1 mirrors the built-in screen, 0 extends.
        val mirroring = android.provider.Settings.Secure.getInt(
            contentResolver, "mirror_built_in_display", 1,
        )
        if (mirroring == 0) {
            Log.e(
                "UxSpace/Main",
                "the glasses are attached but set to extend the phone's screen " +
                    "rather than mirror it, and the workspace cannot be shown on a " +
                    "display in that mode. Switch the external display to mirroring " +
                    "(Settings > Display, or Secure.mirror_built_in_display=1).",
            )
        } else {
            Log.e("UxSpace/Main", "the glasses refused the workspace window", cause)
        }
    }

    /**
     * Rests the phone's screen while the glasses are worn, without losing the
     * phone.
     *
     * Two things have to be true at once and they pull against each other. The
     * phone should not be burning a 6.3-inch OLED that nobody is looking at,
     * out of a battery that is also powering the glasses. And it must stay
     * controllable, because it is the trackpad and the thing whose motion aims
     * the pointer.
     *
     * Letting it sleep satisfies the first and fails the second, and it failed
     * it in exactly the way that matters: the glasses were on, the phone was
     * picked up, its screen stayed dark, and the natural next move was to press
     * the power button — which is a *global* sleep that takes every display
     * with it, the glasses included. A wake lock cannot veto that; it is an
     * explicit instruction to stop.
     *
     * So the screen stays on, black, at the lowest brightness a window may ask
     * for. On this OLED that is nearly as cheap as off, and a touch brings it
     * straight back, which is the one wake path no power policy can switch off.
     *
     * [PhonePickup] is armed too, and is a bonus rather than the mechanism.
     * Significant motion is an optional sensor, and `optional_sensors_disabled`
     * is part of the battery saver's policy — so it stops working precisely
     * when the phone is trying hardest to save power, which is when it would
     * have been most useful. Something that fails under load is not something a
     * control path may depend on.
     */
    /**
     * Whether the phone is currently the remote control.
     *
     * While a video plays, it is. Blanking the screen then hides the only
     * transport controls there are behind a black overlay, and the way back is
     * a tap on what looks like a dead phone — which nobody tries, because the
     * phone looks off and the film is playing fine.
     */
    private fun phoneIsTheRemote(): Boolean =
        WorkspaceController.panoramaStatus == com.uxspace.spatial.PanoramaLayer.Status.PLAYING ||
            WorkspaceController.panoramaStatus == com.uxspace.spatial.PanoramaLayer.Status.PAUSED

    private fun restPhoneScreen(glassesAttached: Boolean) {
        // Power saving gives way to being able to pause the film.
        val shouldRest = glassesAttached && !phoneIsTheRemote()
        // Checked every time, not only on a change. The blanking is what makes
        // a phone in a pocket cost nothing, and it is also what makes one look
        // dead when the session behind it has quietly ended, so the case that
        // needs catching is exactly the one where nothing appears to have
        // changed.
        screenBlanker.liftUnlessJustified(shouldRest)
        if (shouldRest == phoneScreenResting) return
        phoneScreenResting = shouldRest
        screenBlanker.setBlanked(shouldRest)
        pickup.let { if (shouldRest && it.isSupported) it.arm() else it.disarm() }
    }

    /**
     * Re-decides the phone's screen when playback starts or stops.
     *
     * Without this the decision is only revisited when the display list
     * changes, which is not when a film starts. The phone would stay blanked
     * through the whole thing with the transport controls underneath.
     */
    private fun watchPlaybackForTheRemote() {
        WorkspaceController.addPanoramaListener {
            runOnUiThread { restPhoneScreen(GlassesDisplay.find(this) != null) }
        }
    }

    private var phoneScreenResting = false

    // The type is written out because the callback re-arms the very thing being
    // declared, and inference cannot chase its own tail.
    private val pickup: PhonePickup by lazy {
        PhonePickup(this) {
            // Only worth doing if it is actually asleep. Injecting a wake key
            // into an awake phone is harmless but resets its screen timeout,
            // which is the opposite of the point.
            val power = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            if (power?.isInteractive == false) {
                Log.i("UxSpace/Main", "picked up — waking the phone for the trackpad")
                PrivilegedService.key(android.view.Display.DEFAULT_DISPLAY, KeyEvent.KEYCODE_WAKEUP)
            }
            // One-shot sensor: it disarmed itself by firing. Arm it again for
            // the next time the phone is put down and picked up.
            if (phoneScreenResting) pickup.arm()
        }
    }

    /**
     * The stand-in panel that has been asked for: -1 none, 0 off, 1 2D, 2 stereo.
     *
     * Remembered rather than acted on once, because the request usually arrives
     * before the privileged helper is up — creating a trusted display needs it,
     * and it takes seconds to come up, longer if it has to bootstrap itself
     * over ADB. The same race that had the real glasses arriving too early.
     */
    private var requestedStandIn = -1

    /**
     * Creates or removes the stand-in, retrying until the helper can.
     *
     * Retried on a timer rather than driven by the helper's state changes.
     * Listening for the change works only when there is one to hear: the helper
     * can be READY already, become ready in between, or take seconds to
     * bootstrap itself over ADB, and each of those orderings wants different
     * code. Asking again every so often is right for all three and is the
     * cheapest thing in this file.
     */
    private fun applyStandIn(attempt: Int = 0) {
        when (requestedStandIn) {
            0 -> {
                Log.i("UxSpace/Main", "debug: putting the stand-in panel away")
                SimulatedGlassesDisplay.hide()
                requestedStandIn = -1
            }
            1, 2 -> {
                val stereo = requestedStandIn == 2
                if (PrivilegedService.state == State.READY &&
                    SimulatedGlassesDisplay.show(stereo) != null
                ) {
                    Log.i("UxSpace/Main", "debug: standing in for the glasses (stereo=$stereo)")
                    requestedStandIn = -1
                } else if (attempt < STAND_IN_ATTEMPTS) {
                    mainHandler.postDelayed({ applyStandIn(attempt + 1) }, STAND_IN_RETRY_MS)
                    return
                } else {
                    Log.w("UxSpace/Main", "debug: the helper never became ready for a stand-in")
                    requestedStandIn = -1
                    return
                }
            }
            else -> return
        }
        // A virtual display this process created does not reach the display
        // listener, so the sync is asked for rather than waited on.
        mainHandler.post(::syncGlasses)
    }

    /** Ten seconds of asking, which is longer than the helper has ever taken. */
    private val STAND_IN_ATTEMPTS = 20
    private val STAND_IN_RETRY_MS = 500L

    /** Photographs the stand-in once there is something on it. */
    private fun captureWhenDrawn(into: java.io.File, attempt: Int) {
        mainHandler.postDelayed({
            val file = SimulatedGlassesDisplay.current?.capture(into)
            when {
                file != null -> Log.i("UxSpace/Main", "debug: captured the panel to $file")
                attempt < CAPTURE_ATTEMPTS -> captureWhenDrawn(into, attempt + 1)
                else -> Log.w("UxSpace/Main", "debug: nothing was ever drawn on the stand-in")
            }
        }, CAPTURE_SETTLE_MS)
    }

    private val CAPTURE_ATTEMPTS = 12

    /**
     * How long to let a freshly-started workspace draw before photographing it.
     *
     * Long enough for a GL context, a first frame and — where a video is
     * playing — a decoder to produce one. Shorter than that and the capture is
     * of a black panel, which looks exactly like a bug that is not there.
     */
    private val CAPTURE_SETTLE_MS = 1500L

    private var workspaceServiceRunning = false
    private fun setWorkspaceServiceRunning(running: Boolean) {
        if (running == workspaceServiceRunning) return
        if (running) {
            // Android 12+ throws ForegroundServiceStartNotAllowedException if the
            // activity isn't in the foreground when the call fires — this happens
            // when the glasses are plugged in while the user is on another app.
            // Swallow it: onResume will re-run syncGlasses and try again from the
            // foreground state where it succeeds.
            try {
                WorkspaceService.start(this)
                workspaceServiceRunning = true
            } catch (e: IllegalStateException) {
                // Not ForegroundServiceStartNotAllowedException by name: that
                // class arrived in API 31 and naming it in a catch clause makes
                // the method unverifiable on Android 11 and 12, which this
                // still supports. It is an IllegalStateException, and no other
                // IllegalStateException comes out of starting this service.
                Log.w(
                    "UxSpace/Main",
                    "WorkspaceService start deferred — activity not in foreground (${e.message})",
                )
            } catch (e: Exception) {
                Log.e("UxSpace/Main", "WorkspaceService start failed", e)
            }
        } else {
            workspaceServiceRunning = false
            runCatching { WorkspaceService.stop(this) }
        }
    }

    /**
     * Pick which of the three scenes is visible from [PrivilegedService.state] and whether the
     * glasses are connected, and populate the wizard with its current step.
     */
    private fun renderStatus() {
        val glassesShowing = workspace?.isShowing == true
        when {
            PrivilegedService.state != State.READY -> showWizard()
            !glassesShowing -> showScene(showWizard = false, showWaiting = true)
            else -> showScene(showWizard = false, showWaiting = false)
        }
        // The RemoteInput pairing notification is not the primary path, it is the
        // only one — the code has to be typed while the Wireless Debugging
        // dialog is still open, and the shade is the only thing that can be
        // pulled down over it. So a notification that cannot be posted leaves
        // the user with instructions referring to something that will never
        // appear, and the wizard has to say so instead.
        if (PrivilegedService.state == State.NEEDS_PAIRING) {
            if (!PairingNotifier.showPairingPrompt(this)) {
                populateWizard(
                    R.string.privilege_title_pair,
                    R.string.privilege_msg_notifications_off,
                    actionLabel = R.string.privilege_action_open_notification_settings,
                )
            }
        } else {
            PairingNotifier.cancel(this)
        }
    }

    private fun showWizard() {
        showScene(showWizard = true, showWaiting = false)
        when (PrivilegedService.state) {
            State.UNSUPPORTED -> populateWizard(
                R.string.privilege_title_unsupported,
                R.string.privilege_msg_unsupported,
                actionLabel = null,
            )
            State.NEEDS_DEVELOPER_OPTIONS -> populateWizard(
                R.string.privilege_title_dev_options,
                R.string.privilege_msg_dev_options,
                actionLabel = R.string.privilege_action_open_about,
            )
            State.NEEDS_WIRELESS_DEBUGGING -> populateWizard(
                R.string.privilege_title_wireless_debugging,
                R.string.privilege_msg_wireless_debugging,
                actionLabel = R.string.privilege_action_open_wireless_debugging,
            )
            State.NEEDS_PAIRING -> populateWizard(
                R.string.privilege_title_pair,
                R.string.privilege_msg_pair,
                actionLabel = R.string.privilege_action_open_wireless_debugging,
            )
            State.DISCOVERING -> populateWizard(
                R.string.privilege_title_working,
                R.string.privilege_msg_discovering,
                actionLabel = null,
            )
            State.CONNECTING -> populateWizard(
                R.string.privilege_title_working,
                R.string.privilege_msg_connecting,
                actionLabel = null,
            )
            State.STARTING -> populateWizard(
                R.string.privilege_title_working,
                R.string.privilege_msg_starting,
                actionLabel = null,
            )
            State.READY -> Unit // showWizard would not have been called
        }
    }

    private fun showScene(showWizard: Boolean, showWaiting: Boolean) {
        binding.wizardScene.visibility = if (showWizard) View.VISIBLE else View.GONE
        binding.waitingScene.visibility = if (showWaiting) View.VISIBLE else View.GONE
        binding.mainScene.visibility =
            if (!showWizard && !showWaiting) View.VISIBLE else View.GONE
    }

    private fun populateWizard(title: Int, message: Int, actionLabel: Int?) {
        binding.wizardTitle.setText(title)
        binding.wizardMessage.setText(message)
        if (actionLabel == null) {
            binding.setupButton.visibility = View.GONE
        } else {
            binding.setupButton.visibility = View.VISIBLE
            binding.setupButton.setText(actionLabel)
            binding.setupButton.isEnabled = true
        }
    }

    /**
     * The wizard button: each step sends the user to wherever the next action lives in
     * Android Settings. Actual pairing is done via the notification posted while the
     * NEEDS_PAIRING state is active — see [PairingNotifier].
     */
    private fun onSetupAction() {
        when (PrivilegedService.state) {
            State.NEEDS_DEVELOPER_OPTIONS -> openAboutPhone()
            State.NEEDS_WIRELESS_DEBUGGING, State.NEEDS_PAIRING ->
                // Whichever of the two is in the way. Sending someone to the
                // Wireless Debugging screen when what they actually need is to
                // switch notifications back on is a wizard that does not work.
                if (PrivilegedService.state == State.NEEDS_PAIRING &&
                    !PairingNotifier.canPost(this)
                ) {
                    openNotificationSettings()
                } else {
                    openWirelessDebugging()
                }
            else -> Unit
        }
    }

    private fun openAboutPhone() {
        startFirstAvailable(
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
    }

    /**
     * Open Developer Options and scroll to / highlight the Wireless Debugging row. The
     * `:settings:fragment_args_key` extra is the documented way to deep-link to a specific
     * preference inside a Settings page; on Samsung One UI it both scrolls there and
     * briefly highlights the row. Falls back to plain Developer Options, then to the top
     * of Settings.
     */
    /** The notification settings for this app, so the pairing prompt can appear. */
    private fun openNotificationSettings() {
        startFirstAvailable(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.fromParts("package", packageName, null)),
        )
    }

    private fun openWirelessDebugging() {
        val targeted = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(SETTINGS_FRAGMENT_ARG_KEY, WIRELESS_DEBUGGING_PREF_KEY)
            putExtra(
                SETTINGS_SHOW_FRAGMENT_ARGS,
                Bundle().apply { putString(SETTINGS_FRAGMENT_ARG_KEY, WIRELESS_DEBUGGING_PREF_KEY) },
            )
        }
        startFirstAvailable(
            targeted,
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
    }

    /** Try each intent in order; stop at the first one that launches. */
    private fun startFirstAvailable(vararg intents: Intent) {
        for (intent in intents) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
    }

    /**
     * BT mouse → workspace. The cursor + clicks are driven via the privileged
     * helper's raw evdev path (no phone-edge clamping); only the wheel still
     * needs this `dispatchGenericMotionEvent` route — `ACTION_SCROLL` has no
     * clean evdev equivalent and the system already delivers it correctly,
     * including the modifier state used by Ctrl+Alt+Wheel zoom. Every other
     * mouse event is consumed (`return true`) so it doesn't double-fire on
     * the trackpad view or any phone-side UI.
     *
     * (Pointer Capture would have given us raw deltas directly, but it requires this
     * window to hold input focus — which is forbidden: a focused window on display 0
     * makes it top-focused, so GameBooster pauses secondary-display apps; it also ANRs
     * the BT mouse and starves the pseudo-root pairing field. See the onCreate note.
     * The privileged helper's EVIOCGRAB gets the raw deltas with no focus instead.)
     */
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            @Suppress("ConstantConditionIf")
            if (MOUSE_VERBOSE_LOGS && mouseDiagFrameCount < 8) {
                Log.i(
                    "UxSpace/Mouse",
                    "uncaptured ev action=${ev.actionMasked} src=0x${Integer.toHexString(ev.source)} " +
                        "x=${ev.x} y=${ev.y}",
                )
                mouseDiagFrameCount++
            }
            handleMouseEvent(ev)
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * Swallow mouse-as-touch events too — once the wheel works through
     * [dispatchGenericMotionEvent], we don't want the trackpad view to treat a
     * mouse click as a finger tap. Touchscreen events are passed through.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        // The touch that wakes a blanked phone belongs to the waking, not to
        // whatever is underneath a screen that was black a moment ago.
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && screenBlanker.wakeOnTouch()) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun handleMouseEvent(ev: MotionEvent) {
        if (ev.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v == 0f) return
            val ctrlAlt = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON
            if ((ev.metaState and ctrlAlt) == ctrlAlt) {
                // Ctrl+Alt+Wheel → workspace zoom (matches the Windows companion's
                // combo). Was Win+Shift originally; switched because Samsung One UI
                // hard-binds Meta to the launcher.
                val factor = if (v > 0) 1f + v * MOUSE_ZOOM_GAIN
                             else        1f / (1f - v * MOUSE_ZOOM_GAIN)
                WorkspaceController.pinch(factor)
            } else {
                WorkspaceController.scroll(v * MOUSE_SCROLL_GAIN)
            }
        }
        // All other mouse events (HOVER_MOVE, MOVE, BUTTON_PRESS / RELEASE) fall
        // through to the dispatchGenericMotionEvent `return true` consumer — they
        // arrive twice for events the helper missed (no EVIOCGRAB), but we never
        // ACT on them here. Cursor motion + clicks happen via the raw-evdev path.
    }

    private companion object {
        /** Settings preference key for the Wireless Debugging row in Developer Options. */
        const val WIRELESS_DEBUGGING_PREF_KEY = "toggle_adb_wireless"

        /** Settings deep-link extras — preserved across most OEM Settings forks. */
        const val SETTINGS_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
        const val SETTINGS_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"

        /** How long the trackpad's zoom HUD lingers after the last zoom event. */
        const val ZOOM_HUD_HIDE_MS = 1200L

        /** Alpha applied to phone-side toolbar buttons whose action isn't currently
         *  available (Lock toggle without DOF, Layout toggle in PINNED). */
        const val DISABLED_ALPHA = 0.35f

        /** USB Vendor ID assigned to VITURE Technology — used in [onNewIntent] to
         *  tell a glasses USB attach apart from any other device's attach. */
        const val VITURE_VENDOR_ID = 0x35ca

        /** How long after a reconnect attempt to check whether the pose stream came
         *  up; if [WorkspaceController.headTrackingActive] is still false we report the
         *  reconnect failed. Long enough to cover SDK re-init + Carina VIO warm-up. */
        const val DOF_RECONNECT_TIMEOUT_MS = 8_000L

        /** Delay between a real keyboard appearing and the proactive glasses USB
         *  rescan. ~1.5s lets the BT pairing's peak USB churn finish before we
         *  rebind, so the rebind doesn't race against the disruption itself. */
        const val KEYBOARD_CONNECT_RESCAN_MS = 1_500L

        /** Mouse-wheel notch → workspace-scroll fraction. */
        const val MOUSE_SCROLL_GAIN = 0.08f

        /** Ctrl+Alt+Wheel: zoom multiplier per notch (1 notch up = ×1.10, down = ÷1.10). */
        const val MOUSE_ZOOM_GAIN = 0.10f

        /** Flip to true while triaging mouse plumbing; otherwise spam-free. */
        const val MOUSE_VERBOSE_LOGS = false
    }
}
