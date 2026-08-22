package com.uxspace.spatial

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import com.uxspace.glasses.NativeGlasses
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Plays an equirectangular 360° video as the environment around the viewer.
 *
 * The video is decoded by the platform's hardware decoder into a
 * [SurfaceTexture], sampled as an external texture, and drawn onto the inside of
 * a sphere centred on the head. Turning the head turns the camera; there is
 * nothing to move towards, so zooming narrows the field of view like a lens
 * rather than translating.
 *
 * ## Where the work happens
 *
 * Decoding is the platform's — a software decoder would not keep up with 4K, and
 * `MediaPlayer` reaches the same `MediaCodec` hardware path that a bundled
 * player would, without the dependency. Everything else that runs per frame is
 * in the driver: [NativeGlasses.panoMesh] builds the sphere and
 * [NativeGlasses.panoViewProjection] produces the matrix, both writing straight
 * into direct buffers that the GL driver reads without a copy.
 *
 * What stays here is the GL state and the player lifecycle, neither of which is
 * hot: the sphere is uploaded once into a vertex buffer, and a frame costs one
 * `updateTexImage`, one native call per frame for the matrix, and one
 * `glDrawElements` per eye.
 *
 * ## Stereo
 *
 * A stereoscopic 360° frame carries both eyes in one image, usually stacked. The
 * two eyes therefore share a camera and differ only in which half of the texture
 * they sample — see [NativeGlasses.panoViewProjection] for why offsetting the
 * camera instead would fight the footage.
 */
class PanoramaLayer {

    /** Where a panorama comes from, and how its frame is packed. */
    data class Source(
        val uri: Uri,
        /** [NativeGlasses.PANO_MONO], `PANO_OVER_UNDER` or `PANO_SIDE_BY_SIDE`. */
        val layout: Int,
        val label: String,
    )

    /** What the layer is doing, for the interface to report. */
    enum class Status { IDLE, OPENING, PLAYING, PAUSED, FAILED }

    // GL objects. Touched on the GL thread only.
    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uMvp = 0
    private var uTexMatrix = 0
    private var uUvWindow = 0
    private var uTexture = 0
    private var vertexBuffer = 0
    private var indexBuffer = 0
    private var indexCount = 0
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var glReady = false

    /**
     * The surface the decoder writes into. Read from the player thread, written
     * on the GL thread, hence volatile.
     */
    @Volatile private var surface: Surface? = null

    private var player: MediaPlayer? = null

    /**
     * Set by [SurfaceTexture.OnFrameAvailableListener], which fires on an
     * arbitrary thread, and cleared on the GL thread. `updateTexImage` needs a
     * current GL context, so the frame is consumed at the top of the next draw
     * instead of where it is announced.
     */
    private val frameAvailable = AtomicBoolean(false)

    private val pendingSource = AtomicReference<Source?>(null)
    private val pendingRelease = AtomicBoolean(false)

    /** One thread for player lifecycle calls, which do blocking I/O. */
    private val playerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PanoramaPlayer").apply { isDaemon = true }
    }

    @Volatile var status: Status = Status.IDLE
        private set

    @Volatile var source: Source? = null
        private set

    /** Length of the loaded video in milliseconds; `-1` until the decoder knows. */
    @Volatile var durationMs: Int = -1
        private set

    /**
     * View angle, in degrees. Written by [setZoom] from the input thread and read
     * on the GL thread.
     */
    @Volatile private var fovDegrees = NativeGlasses.panoFovForZoom(1f)

    @Volatile private var stereoLayout = NativeGlasses.PANO_MONO

    private val texMatrix = FloatArray(16)
    private val uvWindow = FloatArray(4)

    /**
     * The matrix the driver writes and GL reads — one direct allocation seen two
     * ways, so neither side copies it.
     *
     * The driver is handed the [ByteBuffer]. `GetDirectBufferCapacity` reports a
     * buffer's capacity in *elements*, which for a `FloatBuffer` view is a
     * quarter of the byte count, and a native capacity check then silently
     * rejects a buffer that is in fact the right size.
     */
    private val mvpBytes: ByteBuffer = ByteBuffer
        .allocateDirect(16 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())

    private val mvp: FloatBuffer = mvpBytes.asFloatBuffer()

    /** True once a video is loaded and has a frame to show. */
    val isActive: Boolean
        get() = status == Status.PLAYING || status == Status.PAUSED

    // -- Lifecycle, callable from any thread -----------------------------------

    /** Load and start a panorama. Replaces whatever is playing. */
    fun open(source: Source) {
        pendingSource.set(source)
    }

    /** Stop playback and release the decoder. The sphere and texture stay. */
    fun close() {
        pendingRelease.set(true)
    }

    fun togglePlayPause() = playerExecutor.execute {
        val p = player ?: return@execute
        runCatching {
            if (p.isPlaying) {
                p.pause()
                status = Status.PAUSED
            } else {
                p.start()
                status = Status.PLAYING
            }
        }.onFailure { Log.w(TAG, "play/pause failed", it) }
    }

    /** Jump [deltaMs] forwards or backwards, clamped to the video. */
    fun seekBy(deltaMs: Int) = playerExecutor.execute {
        val p = player ?: return@execute
        runCatching {
            val target = (p.currentPosition + deltaMs).coerceIn(0, p.duration.coerceAtLeast(0))
            p.seekTo(target)
        }.onFailure { Log.w(TAG, "seek failed", it) }
    }

    /**
     * Zoom the view. 1 is neutral; larger magnifies by narrowing the field of
     * view, which is what a lens does and what a panorama at infinity allows.
     */
    fun setZoom(zoom: Float) {
        fovDegrees = NativeGlasses.panoFovForZoom(zoom)
    }

    /** Multiply the current zoom — for a pinch, which reports a ratio. */
    fun pinchZoom(factor: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        setZoom(zoom * factor)
    }

    /**
     * The zoom currently in effect. Read back rather than remembered, so a pinch
     * and the settings slider always agree.
     */
    val zoom: Float
        get() = NativeGlasses.panoFovForZoom(1f) / fovDegrees

    /** How the frame packs its eyes; overrides what the source declared. */
    fun setStereoLayout(layout: Int) {
        stereoLayout = layout
    }

    // -- GL thread -------------------------------------------------------------

    /**
     * Build the program, the sphere and the video texture. Call from
     * `onSurfaceCreated`; a new GL context invalidates everything, so this
     * rebuilds from scratch every time.
     */
    fun onSurfaceCreated() {
        glReady = false
        releaseGl()

        program = buildProgram()
        if (program == 0) return
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uUvWindow = GLES20.glGetUniformLocation(program, "uUvWindow")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")

        if (!uploadSphere()) return

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        // Linear on both axes: the sphere magnifies the texture wherever the
        // viewer zooms in, and nearest sampling makes 4K footage look like a
        // mosaic the moment the field of view drops below the source's own.
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
        )
        // The seam column is duplicated in the mesh, so u never wraps — but the
        // pole rows and any transform slop can still sample just outside, and
        // clamping keeps that from pulling in the opposite edge.
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        val st = SurfaceTexture(textureId)
        st.setOnFrameAvailableListener { frameAvailable.set(true) }
        surfaceTexture = st
        surface = Surface(st)
        glReady = true

        // A context loss mid-playback leaves the player writing into a dead
        // surface; hand it the new one.
        source?.let { pendingSource.compareAndSet(null, it) }
    }

    /**
     * Consume the newest decoded frame and pick up any pending lifecycle change.
     * Call once per frame, before drawing either eye — `updateTexImage` latches
     * one frame, so calling it per eye would show the two eyes different moments
     * of the video.
     */
    fun beginFrame() {
        if (pendingRelease.getAndSet(false)) releasePlayer()
        pendingSource.getAndSet(null)?.let(::startPlayback)
        if (!glReady) return
        if (frameAvailable.compareAndSet(true, false)) {
            surfaceTexture?.updateTexImage()
        }
    }

    /**
     * Draw the sphere for one eye. [eye] is 0 for left, 1 for right; [aspect] is
     * the viewport's width over its height.
     *
     * Restores the buffer bindings on the way out. The rest of the renderer
     * feeds vertices from client-side arrays, and those are silently
     * reinterpreted as offsets into whatever vertex buffer happens to be bound.
     */
    fun draw(eye: Int, headW: Float, headX: Float, headY: Float, headZ: Float, aspect: Float) {
        if (!glReady || !isActive || indexCount == 0) return

        NativeGlasses.panoViewProjection(headW, headX, headY, headZ, fovDegrees, aspect, mvpBytes)
        surfaceTexture?.getTransformMatrix(texMatrix)
        NativeGlasses.panoUvWindow(stereoLayout, eye, uvWindow)

        GLES20.glUseProgram(program)

        // The panorama is the backdrop: it must never occlude the workspace, and
        // it covers every pixel anyway, so it neither tests nor writes depth.
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        // The mesh is wound counter-clockwise seen from the centre, so culling
        // discards the far wall of the sphere before it is shaded — half the
        // fragments, for one state change.
        GLES20.glEnable(GLES20.GL_CULL_FACE)
        GLES20.glFrontFace(GLES20.GL_CCW)
        GLES20.glCullFace(GLES20.GL_BACK)

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBuffer)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexBuffer)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 3, GLES20.GL_FLOAT, false, VERTEX_STRIDE, 0)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(
            aTexCoord, 2, GLES20.GL_FLOAT, false, VERTEX_STRIDE, 3 * Float.SIZE_BYTES,
        )

        mvp.position(0)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform4f(uUvWindow, uvWindow[0], uvWindow[1], uvWindow[2], uvWindow[3])

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)

        GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, 0)

        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDepthMask(true)
    }

    /** Drop every GL object. GL thread only. */
    fun releaseGl() {
        surface?.release()
        surface = null
        surfaceTexture?.let {
            it.setOnFrameAvailableListener(null)
            it.release()
        }
        surfaceTexture = null
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        if (vertexBuffer != 0 || indexBuffer != 0) {
            GLES20.glDeleteBuffers(2, intArrayOf(vertexBuffer, indexBuffer), 0)
            vertexBuffer = 0
            indexBuffer = 0
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        indexCount = 0
        glReady = false
    }

    /** Release the decoder and every GL object. Call when the view is destroyed. */
    fun shutdown() {
        releasePlayer()
        playerExecutor.shutdown()
    }

    // -- Internals -------------------------------------------------------------

    /**
     * Builds the sphere in the driver and uploads it once. Returns false if the
     * driver rejected the tessellation, in which case the layer stays inert
     * rather than drawing a broken mesh.
     */
    private fun uploadSphere(): Boolean {
        val vertexFloats = NativeGlasses.panoVertexCount(RINGS, SECTORS) * VERTEX_FLOATS
        val indices = NativeGlasses.panoIndexCount(RINGS, SECTORS)
        if (vertexFloats <= 0 || indices <= 0) {
            Log.e(TAG, "driver rejected the sphere tessellation")
            return false
        }

        val vertexBytes = ByteBuffer
            .allocateDirect(vertexFloats * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        val indexBytes = ByteBuffer
            .allocateDirect(indices * Short.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())

        // Radius is arbitrary — the image is at infinity and depth is off — but it
        // has to sit inside the near and far planes the driver projects with.
        if (NativeGlasses.panoMesh(RINGS, SECTORS, 1f, vertexBytes) <= 0 ||
            NativeGlasses.panoIndices(RINGS, SECTORS, indexBytes) <= 0
        ) {
            Log.e(TAG, "driver could not fill the sphere buffers")
            return false
        }

        val ids = IntArray(2)
        GLES20.glGenBuffers(2, ids, 0)
        vertexBuffer = ids[0]
        indexBuffer = ids[1]

        vertexBytes.position(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBuffer)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER, vertexFloats * Float.SIZE_BYTES, vertexBytes,
            GLES20.GL_STATIC_DRAW,
        )
        indexBytes.position(0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexBuffer)
        GLES20.glBufferData(
            GLES20.GL_ELEMENT_ARRAY_BUFFER, indices * Short.SIZE_BYTES, indexBytes,
            GLES20.GL_STATIC_DRAW,
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)

        indexCount = indices
        Log.i(TAG, "sphere uploaded: ${vertexFloats / VERTEX_FLOATS} vertices, $indices indices")
        return true
    }

    private fun startPlayback(next: Source) {
        val target = surface ?: run {
            // GL is not up yet — try again on the next frame rather than losing
            // the request.
            pendingSource.compareAndSet(null, next)
            return
        }
        source = next
        stereoLayout = next.layout
        status = Status.OPENING
        durationMs = -1

        playerExecutor.execute {
            releasePlayerLocked()
            runCatching {
                MediaPlayer().apply {
                    setSurface(target)
                    isLooping = true
                    setOnPreparedListener {
                        durationMs = runCatching { it.duration }.getOrDefault(-1)
                        it.start()
                        status = Status.PLAYING
                        Log.i(TAG, "playing ${next.label} (${durationMs} ms)")
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.e(TAG, "player error what=$what extra=$extra for ${next.label}")
                        status = Status.FAILED
                        true
                    }
                    setOnInfoListener { _, what, _ ->
                        // The decoder reports the frame size once it knows it;
                        // useful for spotting an over-under file declared as mono.
                        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                            Log.i(TAG, "first frame: ${videoWidth}x${videoHeight}")
                        }
                        false
                    }
                    setDataSource(next.uri.toString())
                    prepareAsync()
                    player = this
                }
            }.onFailure {
                Log.e(TAG, "could not open ${next.label}", it)
                status = Status.FAILED
            }
        }
    }

    private fun releasePlayer() {
        status = Status.IDLE
        source = null
        durationMs = -1
        playerExecutor.execute { releasePlayerLocked() }
    }

    /** Player thread only. */
    private fun releasePlayerLocked() {
        player?.let {
            runCatching {
                it.setOnPreparedListener(null)
                it.setOnErrorListener(null)
                it.setOnInfoListener(null)
                it.stop()
            }
            runCatching { it.release() }
        }
        player = null
    }

    private fun buildProgram(): Int {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertex == 0 || fragment == 0) return 0
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vertex)
        GLES20.glAttachShader(id, fragment)
        GLES20.glLinkProgram(id)
        // The shaders are owned by the program once linked.
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            Log.e(TAG, "link failed: ${GLES20.glGetProgramInfoLog(id)}")
            GLES20.glDeleteProgram(id)
            return 0
        }
        return id
    }

    private fun compile(type: Int, source: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, source)
        GLES20.glCompileShader(id)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(TAG, "compile failed: ${GLES20.glGetShaderInfoLog(id)}")
            GLES20.glDeleteShader(id)
            return 0
        }
        return id
    }

    private companion object {
        const val TAG = "UxSpace/Panorama"

        /**
         * Sphere tessellation. At 64 × 128 the flat facets are finer than the
         * panel resolves even zoomed in, and the whole mesh is a quarter of a
         * megabyte uploaded once.
         */
        const val RINGS = 64
        const val SECTORS = 128

        /** Three floats of position, two of texture coordinate. */
        const val VERTEX_FLOATS = 5
        const val VERTEX_STRIDE = VERTEX_FLOATS * Float.SIZE_BYTES

        /**
         * `highp` on the texture coordinate is not decoration: `mediump` carries
         * about ten bits of mantissa, and a 4K equirectangular frame needs twelve
         * to address a texel. At `mediump` the image visibly swims as the head
         * turns.
         */
        const val VERTEX_SHADER = """
            uniform mat4 uMvp;
            uniform mat4 uTexMatrix;
            uniform vec4 uUvWindow;
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying highp vec2 vTexCoord;
            void main() {
                vec2 uv = vec2(
                    aTexCoord.x * uUvWindow.x + uUvWindow.y,
                    aTexCoord.y * uUvWindow.z + uUvWindow.w);
                vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = uMvp * aPosition;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying highp vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
