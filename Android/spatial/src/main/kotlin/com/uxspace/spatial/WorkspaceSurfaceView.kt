package com.uxspace.spatial

import android.content.Context
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Log
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay

/**
 * The [GLSurfaceView] the workspace is drawn into — an OpenGL ES 3.0 context rendering
 * continuously, so screen frames and (from M2) head motion update every frame. ES 3 is a
 * superset of the ES 2 calls/shaders used here; it's requested for async PBO framebuffer
 * readback (capture/recording without a glReadPixels pipeline stall).
 *
 * It hosts the same [WorkspaceRenderer] whether it lives in a `Presentation` on the glasses
 * or in the on-phone preview activity.
 */
class WorkspaceSurfaceView(context: Context) : GLSurfaceView(context) {

    val workspaceRenderer = WorkspaceRenderer(
        context = context,
        mainHandler = Handler(Looper.getMainLooper()),
    )

    init {
        setEGLContextClientVersion(3)
        // Multisampling. Without it the default config has none, and every screen edge —
        // which in a surround layout is most of what you look at — shows staircase
        // aliasing against the dark background. Four samples is the sweet spot on mobile
        // tile GPUs: resolved inside tile memory, so the bandwidth cost is small.
        setEGLConfigChooser(MultisampleConfigChooser(samples = 4))
        // Keep the GL context across pause/resume, so the desktop and screens survive a blip.
        preserveEGLContextOnPause = true
        setRenderer(workspaceRenderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }
}

/**
 * Picks an EGL config with multisampling, falling back gracefully.
 *
 * Asking for samples in the simple `setEGLConfigChooser(r, g, b, a, depth, stencil)` form is
 * not possible, and a hard request fails outright on hardware that cannot serve it — hence
 * the explicit walk: try the requested sample count, then any multisampled config, then a
 * plain one. A device that cannot multisample still gets a working context.
 */
private class MultisampleConfigChooser(private val samples: Int) : GLSurfaceView.EGLConfigChooser {

    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        forRequest(egl, display, samples)?.let {
            Log.i(TAG, "EGL config with ${samples}x multisampling")
            return it
        }
        forRequest(egl, display, 2)?.let {
            Log.i(TAG, "EGL config with 2x multisampling (${samples}x unavailable)")
            return it
        }
        val plain = forRequest(egl, display, 0)
        Log.w(TAG, "no multisampled EGL config — edges will alias")
        return plain ?: error("no usable EGL config at all")
    }

    private fun forRequest(egl: EGL10, display: EGLDisplay, samples: Int): EGLConfig? {
        val spec = mutableListOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_DEPTH_SIZE, 16,
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        )
        if (samples > 0) {
            spec += listOf(EGL10.EGL_SAMPLE_BUFFERS, 1, EGL10.EGL_SAMPLES, samples)
        }
        spec += EGL10.EGL_NONE

        val count = IntArray(1)
        val attributes = spec.toIntArray()
        if (!egl.eglChooseConfig(display, attributes, null, 0, count) || count[0] <= 0) {
            return null
        }
        val configs = arrayOfNulls<EGLConfig>(count[0])
        if (!egl.eglChooseConfig(display, attributes, configs, count[0], count)) {
            return null
        }
        return configs.firstOrNull()
    }

    private companion object {
        const val TAG = "UxSpace/EGL"

        /** `EGL_OPENGL_ES2_BIT`; an ES 3 context is served by an ES 2-renderable config. */
        const val EGL_OPENGL_ES2_BIT = 4
    }
}
