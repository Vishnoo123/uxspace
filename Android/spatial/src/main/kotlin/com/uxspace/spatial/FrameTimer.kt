package com.uxspace.spatial

import android.util.Log

/**
 * Frame timing for the workspace renderer.
 *
 * Head-locked rendering is judged on the tail, not the mean: a frame that takes
 * three times as long as the rest is felt as a lurch, while the average stays
 * respectable. So this reports percentiles and the worst frame, and separates
 * two things that look identical from the outside — how long a frame takes to
 * build, and how long it is until the next one starts. The first is the
 * renderer's own cost; the second includes waiting for the display, and a gap
 * between them means the work is elsewhere.
 *
 * The measurement itself has to be cheap enough not to become the thing it
 * measures: two clock reads a frame and an array store, with sorting deferred to
 * the once-a-window report.
 */
internal class FrameTimer(
    private val tag: String,
    /**
     * What the frame is spent on. A total tells you there is a problem; a
     * breakdown tells you where, and the two differ by an afternoon.
     */
    private val phases: Array<String>,
    /** Frames per report. 600 is about ten seconds at 60 Hz. */
    private val window: Int = 600,
) {

    /** Per-phase nanoseconds, one row per phase. */
    private val phaseNanos = Array(phases.size) { LongArray(window) }
    private var phaseMark = 0L

    private val drawNanos = LongArray(window)
    private val intervalNanos = LongArray(window)
    private var count = 0
    private var lastFrameStart = 0L
    private var frameStart = 0L

    /** Sorted scratch, reused so a report does not allocate. */
    private val scratch = LongArray(window)

    fun beginFrame() {
        frameStart = System.nanoTime()
        phaseMark = frameStart
        if (lastFrameStart != 0L && count < window) {
            intervalNanos[count] = frameStart - lastFrameStart
        }
        lastFrameStart = frameStart
    }

    /**
     * Attributes the time since the last mark to [index], and starts the next
     * phase. Phases accumulate within a frame, so a section drawn twice — once
     * per eye — reports the sum, which is what it costs.
     */
    fun phase(index: Int) {
        val now = System.nanoTime()
        if (count < window) {
            phaseNanos[index][count] += now - phaseMark
        }
        phaseMark = now
    }

    /**
     * Closes the frame. [extra] is appended to the report — for anything the
     * caller counts that helps explain the numbers, such as the pose rate.
     */
    fun endFrame(extra: () -> String = { "" }) {
        if (count < window) {
            drawNanos[count] = System.nanoTime() - frameStart
            count++
        }
        if (count < window) return

        // The first interval is meaningless, and a report should not be judged on
        // the frame that preceded the previous report's logging.
        val report = buildString {
            append("frames: ")
            append(summarise(drawNanos, "draw"))
            append("  ")
            append(summarise(intervalNanos, "gap"))
            phases.forEachIndexed { i, name ->
                append("  ")
                append(name)
                append(" ")
                append(median(phaseNanos[i]))
            }
            val tail = extra()
            if (tail.isNotEmpty()) {
                append("  ")
                append(tail)
            }
        }
        Log.i(tag, report)
        count = 0
        phaseNanos.forEach { it.fill(0L) }
    }

    /** Median of a phase, in milliseconds. */
    private fun median(values: LongArray): String {
        System.arraycopy(values, 0, scratch, 0, window)
        scratch.sort()
        return ms(scratch[window / 2])
    }

    /** `label p50/p95/max` in milliseconds, to one decimal. */
    private fun summarise(values: LongArray, label: String): String {
        System.arraycopy(values, 0, scratch, 0, window)
        // Interval slot 0 is never written on the first window; a zero would drag
        // the low percentiles down, so sorting puts it where it does least harm
        // and the percentiles read from the upper part of the array anyway.
        scratch.sort()
        val p50 = scratch[window / 2]
        val p95 = scratch[(window * 95) / 100]
        val max = scratch[window - 1]
        return "$label ${ms(p50)}/${ms(p95)}/${ms(max)}"
    }

    private fun ms(nanos: Long): String {
        val tenths = (nanos + 50_000) / 100_000
        return "${tenths / 10}.${tenths % 10}"
    }
}
