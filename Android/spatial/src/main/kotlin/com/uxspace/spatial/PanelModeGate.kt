package com.uxspace.spatial

/**
 * Decides whether the panel should be asked to change, and refuses to ask twice.
 *
 * ## Why this is a class and not two lines in the controller
 *
 * Asking the glasses to split frames renegotiates the video link. That
 * re-enumerates the display, which recreates the workspace activity, which
 * reopens the file, which reads `st3d` again and asks for the same switch. It
 * is a cycle in the reaction graph, and a cycle cannot be locked out — every
 * step is correct and sequential, it simply never ends. What breaks it is
 * remembering that the decision has already been made.
 *
 * That memory has to outlive the activity, which is the whole difficulty: the
 * thing being restarted is the thing that would have remembered. So the gate
 * lives in a process-scoped object and is deliberately not cleared by teardown.
 *
 * Two guards were written before this one and both failed:
 *
 * * The first was cleared in `closePanorama`, which the panel switch *calls*,
 *   because switching tears the activity down. The guard opened on exactly the
 *   path it existed to close.
 * * The second compared against the renderer's current state instead of the
 *   file, so a panel knocked back to 2D by a renegotiation looked like a fresh
 *   need to switch.
 *
 * Both are pinned in `PanelModeGateTest`. This class has no Android types in it
 * so those tests are plain JVM tests and run in milliseconds.
 */
class PanelModeGate {

    /** The source the panel was last decided for; null when nothing has been. */
    private var decidedFor: String? = null

    /**
     * Whether to ask the panel to change for [source].
     *
     * [stereo] is what the content needs, [panelIsStereo] is where the panel is
     * now. Returns true at most once per source, and only when the two differ.
     */
    fun shouldSwitch(source: String, stereo: Boolean, panelIsStereo: Boolean): Boolean {
        if (decidedFor == source) return false
        // A decision that changes nothing is not a decision. Recording it would
        // mean a file that agreed with the panel once can never ask again, and
        // the panel does get knocked back to 2D on its own.
        if (stereo == panelIsStereo) return false
        decidedFor = source
        return true
    }

    /**
     * The workspace is being torn down.
     *
     * Deliberately does nothing. It exists so the call site reads honestly:
     * teardown happens constantly, most of it caused by the switch itself, and
     * it is not evidence that anything has changed.
     */
    fun onTeardown() = Unit

    /** The viewer closed playback. The next file, even the same one, is new. */
    fun onClosedByViewer() {
        decidedFor = null
    }
}
