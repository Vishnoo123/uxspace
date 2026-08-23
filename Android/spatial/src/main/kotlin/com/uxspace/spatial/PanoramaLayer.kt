package com.uxspace.spatial

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import com.uxspace.glasses.NativeGlasses
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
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
 * Decoding is ExoPlayer's, on the platform's `MediaCodec` hardware path — so 4K
 * and 8K sources play at their own resolution. Everything else that runs per
 * frame is in the driver: [NativeGlasses.panoMesh] builds the sphere and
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
 *
 * Which half belongs to which eye is recorded in the file's `st3d` box, which
 * ExoPlayer parses and reports as [Format.stereoMode] — the main reason it is
 * here rather than `MediaPlayer`, which exposes nothing of the sort. The
 * container's answer beats a guess from the file name, and an explicit choice
 * from the viewer beats both.
 */
class PanoramaLayer(private val context: Context) {

    /** Where a panorama comes from, and how its frame is packed. */
    data class Source(
        val uri: Uri,
        /**
         * [NativeGlasses.PANO_MONO], `PANO_OVER_UNDER`, `PANO_SIDE_BY_SIDE`,
         * `PANO_ANAGLYPH` or `PANO_ROW_INTERLEAVED`.
         */
        val layout: Int,
        val label: String,
        /**
         * [NativeGlasses.PANO_EQUIRECT_360], `PANO_EQUIRECT_180`, `PANO_FLAT`
         * or `PANO_CUBEMAP`.
         */
        val projection: Int = NativeGlasses.PANO_EQUIRECT_360,
        /**
         * Whether the two eyes are the other way round from what the packing
         * usually means — the `right_left`, `bottom_top` and `_rl` variants.
         *
         * A swap rather than a packing of its own, because that is what it is:
         * the frame is split identically and only the labels differ. It also
         * covers the case the format cannot settle, where two files claim the
         * same anaglyph pair with the eyes reversed.
         */
        val swapEyes: Boolean = false,
        /**
         * For [NativeGlasses.PANO_ANAGLYPH], which pair of complementary
         * colours the frame was encoded for.
         */
        val anaglyphPair: Int = NativeGlasses.ANAGLYPH_RED_CYAN,
    ) {
        companion object {
            /**
             * What the library concluded about a file, as something to play.
             *
             * The one place a [com.uxspace.spatial.media.SpatialFormat] becomes
             * a [Source], so that a field added to one and forgotten in the
             * other is a compile error rather than a setting that quietly stops
             * arriving.
             */
            fun of(
                uri: Uri,
                label: String,
                format: com.uxspace.spatial.media.SpatialFormat,
            ): Source = Source(
                uri = uri,
                layout = format.packing,
                label = label,
                projection = format.projection,
                swapEyes = format.swapEyes,
                anaglyphPair = format.anaglyphPair,
            )
        }
    }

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
    private var uRowHeight = 0
    private var uRowParity = 0
    private var uChannelMix = 0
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

    private var player: ExoPlayer? = null

    /**
     * Set by [SurfaceTexture.OnFrameAvailableListener], which fires on an
     * arbitrary thread, and cleared on the GL thread. `updateTexImage` needs a
     * current GL context, so the frame is consumed at the top of the next draw
     * instead of where it is announced.
     */
    private val frameAvailable = AtomicBoolean(false)

    private val pendingSource = AtomicReference<Source?>(null)
    private val pendingRelease = AtomicBoolean(false)

    /**
     * ExoPlayer is single-threaded by contract and does its own work on internal
     * threads, so every call into it goes through this. The main looper is the
     * conventional choice and keeps the listener callbacks somewhere the rest of
     * the app can already reach.
     */
    private val playerHandler = Handler(Looper.getMainLooper())

    /**
     * What the layer is doing, and it tells somebody when that changes.
     *
     * It used to be a plain field. The interface asked for it right after
     * calling `togglePlayPause`, which posts its work to the player thread and
     * returns before the player has done anything — so the button was drawn
     * from the state the layer was in a moment ago and showed play while it
     * played. Tapping again fixed it, which made it look like the tap had been
     * missed rather than the readout being stale.
     */
    @Volatile var status: Status = Status.IDLE
        private set(value) {
            val changed = field != value
            field = value
            if (changed) onStatusChanged?.invoke()
        }

    /** Told whenever [status] changes, from whichever thread changed it. */
    @Volatile var onStatusChanged: (() -> Unit)? = null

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

    /**
     * Frame packing, most authoritative first. [chosenLayout] is the viewer's,
     * [containerLayout] comes from the file's `st3d` box, and [sourceLayout] is
     * what the catalogue guessed from the name and the frame's shape.
     */
    @Volatile private var chosenLayout: Int? = null
    @Volatile private var containerLayout: Int? = null
    @Volatile private var sourceLayout = NativeGlasses.PANO_MONO

    /**
     * How much of the sphere the footage covers. Changing it rebuilds the mesh,
     * which happens on the GL thread at the top of the next frame.
     *
     * Ignored while a file's own mesh is in use — that mesh defines the coverage
     * itself, and more exactly than either of these can.
     */
    @Volatile private var projection = NativeGlasses.PANO_EQUIRECT_360
    @Volatile private var meshDirty = false

    /**
     * How much of the sphere the footage covers, as the file's own `equi` box
     * states it, or null to take it from [projection].
     *
     * The general case: 360° and VR180 are two points on this scale, and a file
     * covering, say, 270° by 140° is neither and is perfectly legal. Before
     * this it was stretched over whichever preset was nearest.
     */
    @Volatile private var equiBounds: FloatArray? = null

    /**
     * Padding around each cube face, as a proportion of the face. From the
     * `cbmp` box, whose figure is in pixels, divided by the pixel width of one
     * face — which is why it cannot be resolved until the frame size is known.
     */
    @Volatile private var cubePadding = 0f

    /** Which pair of colours an anaglyph frame was encoded for. */
    @Volatile private var anaglyphPair = NativeGlasses.ANAGLYPH_RED_CYAN

    /** Whether the eyes are the other way round from what the packing implies. */
    @Volatile private var swapEyes = false

    /**
     * A parsed mesh projection waiting to be uploaded, as a driver handle. Set
     * when a track turns out to carry one, consumed on the GL thread.
     */
    private val pendingMesh = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * One drawable run of a file's mesh: its own buffer, its own primitive type.
     * The file stores the triangles expanded, so there is nothing to index.
     */
    /** Vertices in the screen strip, or 0 when a sphere is being drawn instead. */
    private var screenVertices = 0

    /**
     * How the screen stands. An angle rather than a size: "bigger" means a wider
     * angle, not a larger object at an unknown distance.
     */
    @Volatile private var screenWidthDegrees = DEFAULT_SCREEN_WIDTH_DEG
    @Volatile private var screenDistance = DEFAULT_SCREEN_DISTANCE
    @Volatile private var screenCurvature = DEFAULT_SCREEN_CURVATURE

    /** The decoded frame's own shape, updated when a track is read. */
    @Volatile private var frameAspect = 16f / 9f

    /**
     * The decoded frame's height in pixels, or 0 until the decoder reports one.
     *
     * Needed by exactly one packing — row-interleaved, where a row of the frame
     * is the unit of the thing and normalised coordinates cannot express it.
     */
    @Volatile private var frameHeight = 0

    /** The decoded frame's width in pixels, for sizing a cube map's faces. */
    @Volatile private var frameWidth = 0

    /**
     * Half the interpupillary distance, in metres. Applied to a screen, which
     * stands at a real distance in the room, and never to a sphere — see
     * [NativeGlasses.panoViewProjection].
     */
    @Volatile private var halfIpdMetres = 0.0315f


    private class Run(val buffer: Int, val vertexCount: Int, val glMode: Int)

    /**
     * The file's own geometry, one entry per eye, or null when the sphere is
     * being used. Two entries mean the file gives each eye its own mesh with the
     * texture coordinates already pointing at that eye's half of the frame; one
     * means both eyes share it and the stereo window still has to split it.
     */
    private var fileMeshes: List<List<Run>>? = null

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

    fun togglePlayPause() = playerHandler.post {
        val p = player ?: return@post
        if (p.isPlaying) {
            p.pause()
            status = Status.PAUSED
        } else {
            p.play()
            status = Status.PLAYING
        }
    }

    /** Jump [deltaMs] forwards or backwards, clamped to the video. */
    fun seekBy(deltaMs: Int) = playerHandler.post {
        val p = player ?: return@post
        val end = p.duration.takeIf { it != C.TIME_UNSET } ?: return@post
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0, end))
        positionMs = p.currentPosition.toInt()
    }

    /** Jump to an absolute position, for a scrub bar being dragged. */
    fun seekTo(ms: Int) = playerHandler.post {
        val p = player ?: return@post
        val end = p.duration.takeIf { it != C.TIME_UNSET } ?: return@post
        p.seekTo(ms.toLong().coerceIn(0, end))
        positionMs = p.currentPosition.toInt()
    }

    /**
     * Where playback has reached, in milliseconds, or -1.
     *
     * Cached rather than asked for, because the player may only be touched from
     * the thread that owns it and the interface asking is on another. Refreshed
     * by [refreshPosition], which whoever is showing it calls at whatever rate
     * they are redrawing at — a scrub bar wants it once a second, and nothing
     * wants it at all while no interface is on screen.
     */
    @Volatile var positionMs: Int = -1
        private set

    /** Asks the player where it is, off the caller's thread. */
    fun refreshPosition() = playerHandler.post {
        positionMs = player?.currentPosition?.toInt() ?: -1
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

    /**
     * Set the projection: [NativeGlasses.PANO_EQUIRECT_360] for footage covering
     * the whole sphere, [NativeGlasses.PANO_EQUIRECT_180] for VR180.
     *
     * Getting this wrong is not subtle in the way frame packing is: a VR180 file
     * on a full sphere wraps its footage round the back at half scale, so
     * everything is half as wide as it should be and the world continues behind
     * you where it should stop.
     */
    fun setProjection(projection: Int) {
        if (this.projection == projection) return
        this.projection = projection
        meshDirty = true
    }

    val currentProjection: Int get() = projection

    /**
     * Whether the file supplied its own geometry. When it did, the coverage and
     * lens shape come from the mesh and the 360°/180° choice does not apply.
     */
    @Volatile var usingFileMesh: Boolean = false
        private set

    /**
     * How the frame packs its eyes, as chosen by the viewer. Overrides both the
     * container's declaration and the guess from the file name — a person looking
     * at the result knows better than either.
     */
    fun setStereoLayout(layout: Int) {
        chosenLayout = layout
    }

    /** The packing actually in use, and where it came from. */
    val stereoLayout: Int
        get() = chosenLayout ?: containerLayout ?: sourceLayout

    val stereoLayoutOrigin: String
        get() = when {
            chosenLayout != null -> "chosen"
            containerLayout != null -> "from the file"
            else -> "guessed"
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
        uRowHeight = GLES20.glGetUniformLocation(program, "uRowHeight")
        uRowParity = GLES20.glGetUniformLocation(program, "uRowParity")
        uChannelMix = GLES20.glGetUniformLocation(program, "uChannelMix")
        // A location of -1 means the name is not in the linked program, and
        // glUniform on -1 is silently ignored — so a typo or a uniform the
        // compiler decided was unused disables a whole feature with no error
        // anywhere. Worth one line at startup.
        Log.i(
            TAG,
            "uniforms: mvp=$uMvp texMatrix=$uTexMatrix uvWindow=$uUvWindow " +
                "rowHeight=$uRowHeight rowParity=$uRowParity channelMix=$uChannelMix",
        )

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
        if (meshDirty) {
            meshDirty = false
            uploadSphere()
        }
        pendingMesh.getAndSet(0L).takeIf { it != 0L }?.let(::uploadMesh)
        if (frameAvailable.compareAndSet(true, false)) {
            surfaceTexture?.updateTexImage()
        }
        // Once a frame, not once an eye: the transform belongs to the frame that
        // was just latched, and asking twice asks the same question twice.
        surfaceTexture?.getTransformMatrix(texMatrix)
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
        val meshes = fileMeshes
        val flat = meshes == null && screenVertices > 0
        if (!glReady || !isActive) return
        if (meshes == null && indexCount == 0 && screenVertices == 0) return

        // A screen stands at a real distance, so each eye sees it from where
        // that eye is. A sphere does not: it is at a fixed radius with the same
        // geometry for both, and displacing the camera inside it would invent
        // parallax against a wall that is not there.
        val eyeOffset = if (flat) {
            if (eye == 0) -halfIpdMetres else halfIpdMetres
        } else {
            0f
        }
        NativeGlasses.panoViewProjection(
            headW, headX, headY, headZ, fovDegrees, aspect, eyeOffset, mvpBytes,
        )
        // A file that supplies one mesh per eye has already aimed each one at its
        // own half of the frame, so splitting it again would halve it twice.
        val perEyeMeshes = meshes != null && meshes.size > 1
        val layout = if (perEyeMeshes) NativeGlasses.PANO_MONO else stereoLayout
        // Which eye's picture this eye should be shown, which is not the same
        // question as which eye is being drawn: a `right_left` file packs them
        // the other way round.
        val sourceEye = if (swapEyes) 1 - eye.coerceIn(0, 1) else eye.coerceIn(0, 1)
        eyeWindow(layout, sourceEye)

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

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glEnableVertexAttribArray(aTexCoord)

        mvp.position(0)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform4f(uUvWindow, uvWindow[0], uvWindow[1], uvWindow[2], uvWindow[3])

        // The two packings a texture window cannot express. Both uniforms are
        // zero for every other packing, which is the shader's own idle path.
        val interleaved = layout == NativeGlasses.PANO_ROW_INTERLEAVED && frameHeight > 1
        if (layout != loggedLayout) {
            loggedLayout = layout
            Log.i(
                TAG,
                "packing ${PanoramaCatalogue.layoutLabel(layout)}: " +
                    "frame ${frameWidth}x$frameHeight, " +
                    "rows ${if (interleaved) frameHeight else 0}, " +
                    "anaglyph ${layout == NativeGlasses.PANO_ANAGLYPH}",
            )
        }
        GLES20.glUniform1f(uRowHeight, if (interleaved) frameHeight.toFloat() else 0f)
        GLES20.glUniform1f(uRowParity, sourceEye.toFloat())
        if (layout == NativeGlasses.PANO_ANAGLYPH) {
            channelMix(sourceEye)
            GLES20.glUniform3f(uChannelMix, mix[0], mix[1], mix[2])
        } else {
            GLES20.glUniform3f(uChannelMix, 0f, 0f, 0f)
        }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        setFiltering(interleaved)

        if (meshes != null) {
            // The file's own geometry. Its winding is whatever the camera vendor
            // chose, so culling comes off for it — the sphere's does not.
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            for (run in meshes[eye.coerceIn(0, meshes.size - 1)]) {
                bindVertices(run.buffer)
                GLES20.glDrawArrays(run.glMode, 0, run.vertexCount)
            }
        } else if (flat) {
            // The strip is built facing the viewer, but a screen is a single
            // surface with nothing behind it — culling would only hide it if the
            // winding were ever wrong, and showing nothing is worse than showing
            // its back.
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            bindVertices(vertexBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, screenVertices)
        } else {
            bindVertices(vertexBuffer)
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexBuffer)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, 0)
        }

        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDepthMask(true)
    }

    /**
     * Loads [uvWindow] with the half of the frame this eye samples.
     *
     * Cached, because it is a function of the packing and the eye and neither
     * changes between frames — and the alternative was two calls across the JNI
     * boundary every frame to be told the same four numbers.
     */
    private fun eyeWindow(layout: Int, eye: Int) {
        val key = layout * 2 + eye.coerceIn(0, 1)
        if (key == cachedWindowKey) return
        NativeGlasses.panoUvWindow(layout, eye, uvWindow)
        cachedWindowKey = key
    }


    /**
     * Nearest sampling while row-interleaved, linear the rest of the time.
     *
     * Interleaving is the one packing where a neighbouring texel is not a
     * neighbouring part of the picture but *the other eye*. The shader aims at
     * the middle of the row it wants, and then the external texture's own
     * transform — a crop of a fraction of a pixel, which every decoder applies
     * — moves the sample just off centre. Linear filtering obligingly blends in
     * the row next door, and both eyes appear at once, ghosted. That is exactly
     * what it did.
     *
     * Nearest costs the smoothing everywhere else, which is why it is not
     * simply left on: a sphere magnifies its texture wherever somebody zooms
     * in, and nearest makes 4K footage look like a mosaic. So it is switched
     * per draw, which is one GL call against a state the driver is already
     * touching.
     */
    private fun setFiltering(nearest: Boolean) {
        if (nearest == filteringIsNearest) return
        filteringIsNearest = nearest
        val mode = if (nearest) GLES20.GL_NEAREST else GLES20.GL_LINEAR
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, mode,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, mode,
        )
    }

    private var filteringIsNearest = false

    /** Which `(layout, eye)` [uvWindow] currently holds; -1 when unset. */
    private var cachedWindowKey = -1

    /** The packing last reported, so the line appears once rather than per frame. */
    private var loggedLayout = -1

    /** The anaglyph channel weights for one eye, cached the same way. */
    private val mix = FloatArray(3)
    private var cachedMixKey = -1

    private fun channelMix(eye: Int) {
        val key = anaglyphPair * 2 + eye.coerceIn(0, 1)
        if (key == cachedMixKey) return
        NativeGlasses.anaglyphMix(anaglyphPair, eye, mix)
        cachedMixKey = key
    }

    /** Points the attribute pointers at a buffer of interleaved `[x, y, z, u, v]`. */
    private fun bindVertices(buffer: Int) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffer)
        GLES20.glVertexAttribPointer(aPosition, 3, GLES20.GL_FLOAT, false, VERTEX_STRIDE, 0)
        GLES20.glVertexAttribPointer(
            aTexCoord, 2, GLES20.GL_FLOAT, false, VERTEX_STRIDE, 3 * Float.SIZE_BYTES,
        )
    }

    /** Drop every GL object. GL thread only. */
    fun releaseGl() {
        releaseFileMeshes()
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
        screenVertices = 0
        glReady = false
    }

    /** Release the decoder. Call when the view is destroyed. */
    fun shutdown() = releasePlayer()

    // -- Internals -------------------------------------------------------------

    /**
     * Builds the sphere in the driver and uploads it once. Returns false if the
     * driver rejected the tessellation, in which case the layer stays inert
     * rather than drawing a broken mesh.
     */
    private fun uploadSphere(): Boolean {
        // Going back to the sphere means the file's mesh, if any, no longer
        // applies.
        releaseFileMeshes()
        return when (projection) {
            NativeGlasses.PANO_FLAT -> uploadScreen()
            NativeGlasses.PANO_CUBEMAP -> uploadCube()
            else -> uploadEquirect()
        }
    }

    /**
     * The bounds the sphere should cover: the file's own if it stated them,
     * otherwise whatever the projection is shorthand for.
     */
    private fun currentBounds(): FloatArray? = equiBounds ?: FloatArray(4).also {
        if (NativeGlasses.panoBounds(projection, it) != 0) {
            // Not a patch of a sphere at all. Null means the whole one, which is
            // the safe reading for a projection that got this far by mistake.
            it[0] = 0f
        }
    }

    private fun uploadEquirect(): Boolean {
        val bounds = currentBounds()
        val vertexFloats = NativeGlasses.panoVertexCount(RINGS, SECTORS) * VERTEX_FLOATS
        val capacity = NativeGlasses.panoIndexCount(RINGS, SECTORS)
        if (vertexFloats <= 0 || capacity <= 0) {
            Log.e(TAG, "driver rejected the sphere tessellation")
            return false
        }

        val vertexBytes = ByteBuffer
            .allocateDirect(vertexFloats * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        val indexBytes = ByteBuffer
            .allocateDirect(capacity * Short.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())

        // Radius is arbitrary — the image is at infinity and depth is off — but it
        // has to sit inside the near and far planes the driver projects with.
        val indices = NativeGlasses.panoIndices(RINGS, SECTORS, bounds, indexBytes)
        if (NativeGlasses.panoMesh(RINGS, SECTORS, 1f, bounds, vertexBytes) <= 0 || indices <= 0) {
            Log.e(TAG, "driver could not fill the sphere buffers")
            return false
        }

        uploadGeometry(vertexBytes, vertexFloats, indexBytes, indices)
        Log.i(
            TAG,
            "sphere uploaded: ${vertexFloats / VERTEX_FLOATS} vertices, $indices indices, " +
                "bounds ${bounds?.joinToString()}",
        )
        return true
    }

    /**
     * The six faces of a cube map, which recent 360° material increasingly
     * ships instead of an equirectangular frame — it spends its pixels evenly
     * rather than crowding them into the poles nobody looks at.
     */
    private fun uploadCube(): Boolean {
        val vertexFloats = NativeGlasses.cubeVertexCount(CUBE_CELLS) * VERTEX_FLOATS
        val indices = NativeGlasses.cubeIndexCount(CUBE_CELLS)
        if (vertexFloats <= 0 || indices <= 0) {
            Log.e(TAG, "driver rejected the cube tessellation")
            return false
        }
        val vertexBytes = ByteBuffer
            .allocateDirect(vertexFloats * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        val indexBytes = ByteBuffer
            .allocateDirect(indices * Short.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())

        if (NativeGlasses.cubeMesh(CUBE_CELLS, 1f, cubePadding, vertexBytes) <= 0 ||
            NativeGlasses.cubeIndices(CUBE_CELLS, indexBytes) != indices
        ) {
            Log.e(TAG, "driver could not fill the cube buffers")
            return false
        }

        uploadGeometry(vertexBytes, vertexFloats, indexBytes, indices)
        Log.i(TAG, "cube map uploaded: six faces, padding $cubePadding of a face")
        return true
    }

    /**
     * Puts an indexed mesh into the two buffers the sphere path uses.
     *
     * A projection change rebuilds the mesh; the buffers are reused rather than
     * allocating a new pair each time and orphaning the old one.
     */
    private fun uploadGeometry(
        vertexBytes: ByteBuffer,
        vertexFloats: Int,
        indexBytes: ByteBuffer,
        indices: Int,
    ) {
        if (vertexBuffer == 0 || indexBuffer == 0) {
            val ids = IntArray(2)
            GLES20.glGenBuffers(2, ids, 0)
            vertexBuffer = ids[0]
            indexBuffer = ids[1]
        }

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

        // The count the driver wrote, not the capacity: a cropped sphere keeps
        // the polar triangles a full one drops, so the two differ.
        indexCount = indices
        screenVertices = 0
    }

    /**
     * Builds the screen an ordinary picture is shown on. GL thread.
     *
     * A triangle strip with no index buffer: a cylinder needs no tessellation
     * vertically, and the columns are consecutive.
     */
    private fun uploadScreen(): Boolean {
        val count = NativeGlasses.screenVertexCount(SCREEN_SEGMENTS)
        if (count <= 0) {
            Log.e(TAG, "driver rejected the screen")
            return false
        }
        val bytes = ByteBuffer
            .allocateDirect(count * VERTEX_FLOATS * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        // The picture's shape after the stereo split, not the frame's: a
        // side-by-side film that is 3840x1080 on disc is 16:9 per eye, and the
        // frame's own 32:9 would give a screen twice as wide as the picture.
        val aspect = when (stereoLayout) {
            NativeGlasses.PANO_SIDE_BY_SIDE -> frameAspect / 2f
            NativeGlasses.PANO_OVER_UNDER -> frameAspect * 2f
            else -> frameAspect
        }
        if (NativeGlasses.screenMesh(
                SCREEN_SEGMENTS,
                screenDistance,
                screenWidthDegrees,
                aspect,
                screenCurvature,
                bytes,
            ) != count
        ) {
            Log.e(TAG, "driver could not fill the screen buffer")
            return false
        }

        if (vertexBuffer == 0) {
            val ids = IntArray(1)
            GLES20.glGenBuffers(1, ids, 0)
            vertexBuffer = ids[0]
        }
        bytes.position(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBuffer)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, bytes.capacity(), bytes, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        screenVertices = count
        // The sphere's index buffer, if one was built, no longer applies.
        indexCount = 0
        Log.i(TAG, "screen: $count vertices, ${aspect}:1 across $screenWidthDegrees degrees")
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
        sourceLayout = next.layout
        swapEyes = next.swapEyes
        anaglyphPair = next.anaglyphPair
        cachedMixKey = -1
        // A new file has not stated its own coverage yet; until it does, the
        // projection stands for it.
        equiBounds = null
        cubePadding = 0f
        frameHeight = 0
        frameWidth = 0
        setProjection(next.projection)
        // A new file gets a clean slate: the previous file's container answer and
        // the viewer's correction to it both described that file, not this one.
        containerLayout = null
        chosenLayout = null
        // The previous file's mesh describes the previous file.
        pendingMesh.getAndSet(0L).takeIf { it != 0L }?.let(NativeGlasses::meshFree)
        meshDirty = true
        status = Status.OPENING
        durationMs = -1

        playerHandler.post {
            releasePlayerOnHandler()
            runCatching {
                val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context)
                trackSelector = selector
                aimTrackSelectionAtThePanel(selector, next.layout)
                ExoPlayer.Builder(context)
                    .setLooper(Looper.getMainLooper())
                    .setTrackSelector(selector)
                    .build()
                    .apply {
                        setVideoSurface(target)
                        repeatMode = Player.REPEAT_MODE_ONE
                        addListener(playerListener(next))
                        setMediaItem(mediaItemFor(next))
                        prepare()
                        play()
                        player = this
                    }
            }.onFailure {
                Log.e(TAG, "could not open ${next.label}", it)
                status = Status.FAILED
            }
        }
    }

    /**
     * The track selector, so the quality ceiling can be raised once the packing
     * is known. Player thread only.
     */
    private var trackSelector:
        androidx.media3.exoplayer.trackselection.DefaultTrackSelector? = null

    /**
     * Builds the media item, naming the container where the URL implies one.
     *
     * A local file needs none of this — the first bytes say what it is. A
     * manifest does: a DASH `.mpd` and an HLS `.m3u8` are both text, and plenty
     * of servers hand them over as `application/octet-stream`, which leaves the
     * player sniffing XML for a video header it will not find.
     */
    @androidx.media3.common.util.UnstableApi
    private fun mediaItemFor(source: Source): MediaItem {
        val uri = source.uri.toString()
        val builder = MediaItem.Builder().setUri(source.uri)
        com.uxspace.spatial.media.StreamSource.mimeTypeFor(uri)?.let {
            Log.i(TAG, "${source.label} looks like $it")
            builder.setMimeType(it)
        }
        return builder.build()
    }

    /**
     * Tells the player to choose renditions for the glasses rather than for the
     * phone.
     *
     * Left to itself, media3 sizes its choice to the display it is given, and
     * the display it is given is a phone: six inches at arm's length, where
     * 1080p is generous and anything more is waste. These glasses are 1920x1080
     * *per eye* across fifty degrees, and it is worse than that for the packed
     * formats — a side-by-side stream needs 3840 across before either eye sees
     * a full picture, and an over-under one needs 2160 down.
     *
     * So the ceiling comes from the panel and the packing. The floor matters
     * too and is the less obvious half: without one, a slow second drops the
     * stream to a low rendition, and a low rendition magnified across fifty
     * degrees does not look like a soft picture but like a broken one. Better
     * to let the buffer run down and recover than to show that.
     *
     * A panorama is a different question again, and the answer is "as much as
     * there is": only a fraction of a sphere is on the panel at once, so a 4K
     * 360 video puts about five hundred pixels across a screen 1920 wide. There
     * is no such thing as too much, and the cap exists only because the decoder
     * has one.
     */
    @androidx.media3.common.util.UnstableApi
    private fun aimTrackSelectionAtThePanel(
        selector: androidx.media3.exoplayer.trackselection.DefaultTrackSelector,
        layout: Int,
    ) {
        val panoramic = projection != NativeGlasses.PANO_FLAT
        val (maxWidth, maxHeight) = if (panoramic) {
            com.uxspace.spatial.media.StreamSource.maximumPanoramaSize()
        } else {
            com.uxspace.spatial.media.StreamSource.maximumVideoSize(layout)
        }
        selector.setParameters(
            selector.buildUponParameters()
                .setMaxVideoSize(maxWidth, maxHeight)
                // Half of one eye is the point below which magnifying it across
                // the panel stops being soft and starts being wrong.
                .setMinVideoSize(
                    com.uxspace.spatial.media.StreamSource.EYE_WIDTH / 2,
                    com.uxspace.spatial.media.StreamSource.EYE_HEIGHT / 2,
                )
                // The phone's own screen must not enter into it. This is the
                // setting that otherwise quietly caps everything at 1080p.
                .setViewportSizeToPhysicalDisplaySize(context, false)
                .setViewportSize(maxWidth, maxHeight, false)
                .build(),
        )
        Log.i(TAG, "asking for up to ${maxWidth}x$maxHeight (panorama=$panoramic)")
    }

    private fun playerListener(source: Source) = object : Player.Listener {

        override fun onPlaybackStateChanged(state: Int) {
            if (state != Player.STATE_READY) return
            val p = player ?: return
            durationMs = p.duration.takeIf { it != C.TIME_UNSET }?.toInt() ?: -1
            status = if (p.isPlaying) Status.PLAYING else Status.PAUSED
            Log.i(TAG, "playing ${source.label} ($durationMs ms)")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (status == Status.PLAYING || status == Status.PAUSED) {
                status = if (isPlaying) Status.PLAYING else Status.PAUSED
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "playback failed for ${source.label}: ${error.errorCodeName}", error)
            status = Status.FAILED
        }

        /**
         * Reads what the file itself says about its frame, which is the whole
         * reason for using ExoPlayer here.
         */
        override fun onTracksChanged(tracks: Tracks) {
            val format = selectedVideoFormat(tracks) ?: return
            Log.i(
                TAG,
                "video ${format.width}x${format.height} ${format.sampleMimeType} " +
                    "stereoMode=${format.stereoMode}",
            )
            if (format.width > 0 && format.height > 0) {
                frameWidth = format.width
                frameHeight = format.height
                val measured = format.width.toFloat() / format.height
                if (measured != frameAspect) {
                    frameAspect = measured
                    // A screen is cut to the picture's shape, so its size is not
                    // known until the decoder reports one.
                    meshDirty = true
                }
            }
            format.projectionData?.let(::adoptProjection)
            containerLayout = when (format.stereoMode) {
                C.STEREO_MODE_MONO -> NativeGlasses.PANO_MONO
                C.STEREO_MODE_TOP_BOTTOM -> NativeGlasses.PANO_OVER_UNDER
                C.STEREO_MODE_LEFT_RIGHT -> NativeGlasses.PANO_SIDE_BY_SIDE
                // STEREO_MODE_STEREO_MESH packs the eyes into a mesh rather than
                // halves of the frame; nothing here can split that.
                else -> null
            }
            containerLayout?.let {
                Log.i(TAG, "${source.label} declares ${PanoramaCatalogue.layoutLabel(it)}")
                settleViewingMode(it)
                // A packing the file declared may be wider or taller than the
                // one guessed from its name, and the ceiling was set from the
                // guess. Raising it here lets an adaptive stream step up to the
                // rendition that actually fills both eyes.
                trackSelector?.let { selector -> aimTrackSelectionAtThePanel(selector, it) }
            }
        }
    }

    /**
     * Reads what the file's own `proj` box says, and acts on it.
     *
     * The box is the strongest statement there is about the geometry: it is
     * written by whatever stitched the footage, which knew. A name and a frame
     * shape are guesses at the same question.
     *
     * The kind is settled here, cheaply and inline. Only a carried mesh needs
     * the second, expensive step — the payload is deflated and its size comes
     * from the file — and that goes to its own thread rather than sitting on
     * whichever one happens to deliver the track change.
     */
    /**
     * Puts the panel into the mode the content needs, once `st3d` has arrived.
     *
     * Only the panel. An earlier version of this also re-derived the
     * *projection* from the per-eye frame shape, on the theory that a square
     * over-under frame had been misread as flat. The theory was right and the
     * remedy was wrong: `detectProjection` looks at the name as well as the
     * shape, and for this material it answers "screen" even when handed a
     * correct 4096x2048 half. So a 360° film that was playing across the whole
     * sphere got downgraded to a rectangle floating in black, and the log line
     * explaining it — "one eye is 4096x2048, so this is screen and not 360°" —
     * read like a discovery rather than a mistake.
     *
     * The projection already has two better sources: the `sv3d` box, which
     * [adoptProjection] applies, and whatever the viewer or the caller asked
     * for. Neither should lose to a guess.
     */
    private fun settleViewingMode(declared: Int) {
        val current = source ?: return
        WorkspaceController.settlePanelForContent(
            current.uri,
            declared != NativeGlasses.PANO_MONO,
        )
    }

    private fun adoptProjection(projectionData: ByteArray) {
        val detail = FloatArray(4)
        when (NativeGlasses.projKind(projectionData, detail)) {
            NativeGlasses.PROJ_EQUIRECT -> {
                equiBounds = detail
                // Bounds outrank the 360-or-180 guess, so a file covering
                // neither is finally drawn as what it is.
                projection = NativeGlasses.PANO_EQUIRECT_360
                meshDirty = true
                Log.i(TAG, "file states equirectangular bounds ${detail.joinToString()}")
            }
            NativeGlasses.PROJ_CUBEMAP -> {
                // The box counts padding in pixels; the mesh works in fractions
                // of a face, and layout 0 is three faces across.
                val facePixels = frameWidth / 3f
                cubePadding = if (facePixels > 0f) {
                    (detail[1] / facePixels).coerceIn(0f, 0.45f)
                } else {
                    0f
                }
                equiBounds = null
                projection = NativeGlasses.PANO_CUBEMAP
                meshDirty = true
                Log.i(TAG, "file is a cube map, ${detail[1].toInt()} px padding per face")
            }
            NativeGlasses.PROJ_MESH -> adoptMeshProjection(projectionData)
            else -> Log.w(TAG, "projection box says nothing this can read")
        }
    }

    /**
     * Takes the mesh out of a file that carries one, off the calling thread.
     */
    private fun adoptMeshProjection(projectionData: ByteArray) {
        Thread({
            val handle = NativeGlasses.meshParse(projectionData)
            if (handle == 0L) {
                Log.w(TAG, "projection box carries no mesh this can read")
                return@Thread
            }
            // A mesh arriving while another is still queued would strand the
            // older handle; free it here rather than leaking it.
            val previous = pendingMesh.getAndSet(handle)
            if (previous != 0L) NativeGlasses.meshFree(previous)
            Log.i(TAG, "mesh projection: ${NativeGlasses.meshCount(handle)} mesh(es)")
        }, "PanoramaMesh").start()
    }

    /** GL thread. Uploads a parsed mesh and takes over from the sphere. */
    private fun uploadMesh(handle: Long) {
        try {
            val eyeCount = NativeGlasses.meshCount(handle)
            if (eyeCount <= 0) return
            val info = IntArray(3)
            val uploaded = ArrayList<List<Run>>(eyeCount)
            for (eye in 0 until eyeCount) {
                val runs = ArrayList<Run>()
                for (sub in 0 until NativeGlasses.meshSubmeshCount(handle, eye)) {
                    if (NativeGlasses.meshSubmeshInfo(handle, eye, sub, info) != 0) continue
                    val (drawMode, vertexCount) = info[0] to info[1]
                    if (vertexCount <= 0) continue
                    val bytes = ByteBuffer
                        .allocateDirect(vertexCount * VERTEX_FLOATS * Float.SIZE_BYTES)
                        .order(ByteOrder.nativeOrder())
                    if (NativeGlasses.meshCopy(handle, eye, sub, bytes) != vertexCount) continue
                    bytes.position(0)
                    val ids = IntArray(1)
                    GLES20.glGenBuffers(1, ids, 0)
                    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, ids[0])
                    GLES20.glBufferData(
                        GLES20.GL_ARRAY_BUFFER, bytes.capacity(), bytes, GLES20.GL_STATIC_DRAW,
                    )
                    runs += Run(ids[0], vertexCount, glDrawMode(drawMode))
                }
                if (runs.isNotEmpty()) uploaded += runs
            }
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            if (uploaded.isEmpty()) return
            releaseFileMeshes()
            fileMeshes = uploaded
            usingFileMesh = true
            Log.i(
                TAG,
                "using the file's mesh: ${uploaded.size} eye(s), " +
                    "${uploaded.sumOf { runs -> runs.sumOf { it.vertexCount } }} vertices",
            )
        } finally {
            NativeGlasses.meshFree(handle)
        }
    }

    private fun glDrawMode(fileMode: Int): Int = when (fileMode) {
        1 -> GLES20.GL_TRIANGLE_STRIP
        2 -> GLES20.GL_TRIANGLE_FAN
        else -> GLES20.GL_TRIANGLES
    }

    /** GL thread. */
    private fun releaseFileMeshes() {
        fileMeshes?.forEach { runs ->
            runs.forEach { GLES20.glDeleteBuffers(1, intArrayOf(it.buffer), 0) }
        }
        fileMeshes = null
        usingFileMesh = false
    }

    private fun selectedVideoFormat(tracks: Tracks): Format? = tracks.groups
        .asSequence()
        .filter { it.type == C.TRACK_TYPE_VIDEO }
        .flatMap { group ->
            (0 until group.length).asSequence()
                .filter(group::isTrackSelected)
                .map(group::getTrackFormat)
        }
        .firstOrNull()

    private fun releasePlayer() {
        trackSelector = null
        status = Status.IDLE
        source = null
        durationMs = -1
        containerLayout = null
        chosenLayout = null
        playerHandler.post { releasePlayerOnHandler() }
    }

    /** [playerHandler] only — ExoPlayer must be touched from one thread. */
    private fun releasePlayerOnHandler() {
        player?.release()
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
         * Columns across the screen. Enough that a curved one shows no facets,
         * and irrelevant to cost — a strip of a few hundred vertices, drawn once
         * per eye.
         */
        const val SCREEN_SEGMENTS = 48

        /** About the angle a cinema screen subtends from the middle of the stalls. */
        const val DEFAULT_SCREEN_WIDTH_DEG = 45f

        /** Far enough that the eyes relax, near enough not to feel painted on. */
        const val DEFAULT_SCREEN_DISTANCE = 4f

        /**
         * Slightly curved by default: enough that the edges stay the same
         * distance away, not so much that the picture looks bent.
         */
        const val DEFAULT_SCREEN_CURVATURE = 0.35f

        /**
         * Sphere tessellation. At 64 × 128 the flat facets are finer than the
         * panel resolves even zoomed in, and the whole mesh is a quarter of a
         * megabyte uploaded once.
         */
        const val RINGS = 64
        const val SECTORS = 128

        /**
         * Cells per cube face. A cube face is flat and its texture maps onto it
         * linearly, so one cell is already geometrically exact — the
         * subdivision exists only so that the six faces are more than 24
         * vertices, which some drivers handle badly as a vertex buffer.
         */
        const val CUBE_CELLS = 4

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
            varying highp vec2 vFrameCoord;
            void main() {
                vec2 uv = vec2(
                    aTexCoord.x * uUvWindow.x + uUvWindow.y,
                    aTexCoord.y * uUvWindow.z + uUvWindow.w);
                // Both: the finished texture coordinate for the ordinary path,
                // and the frame-space one the row picker has to do its
                // arithmetic in before the transform is applied.
                vFrameCoord = uv;
                vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = uMvp * aPosition;
            }
        """

        /**
         * Both branches are on uniforms, so every fragment in a draw takes the
         * same one and the hardware never diverges. That is what makes it
         * affordable to serve four packings from one program rather than
         * compiling four and switching between them mid-frame.
         *
         * The row arithmetic needs `highp`: `mediump` is only guaranteed ten
         * bits of mantissa, and picking row 1079 of 2160 needs to distinguish
         * integers a thousand apart.
         */
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform samplerExternalOES uTexture;
            uniform mat4 uTexMatrix;
            uniform float uRowHeight;
            uniform float uRowParity;
            uniform vec3 uChannelMix;
            varying highp vec2 vTexCoord;
            varying highp vec2 vFrameCoord;
            void main() {
                vec2 uv = vTexCoord;
                if (uRowHeight > 0.5) {
                    // Every second row of the frame is this eye's. Stretch this
                    // eye's half back over the whole picture: the output row
                    // lands on a source row, and the half-texel keeps the
                    // sample at that texel's middle so filtering returns it
                    // rather than a blend of both eyes.
                    float eyeRow = floor((1.0 - vFrameCoord.y) * uRowHeight * 0.5);
                    float row = eyeRow * 2.0 + uRowParity;
                    vec2 frame = vec2(vFrameCoord.x, 1.0 - (row + 0.5) / uRowHeight);
                    uv = (uTexMatrix * vec4(frame, 0.0, 1.0)).xy;
                }
                vec4 colour = texture2D(uTexture, uv);
                if (uChannelMix.r + uChannelMix.g + uChannelMix.b > 0.0) {
                    // An anaglyph frame keeps one eye in the channels its filter
                    // passes, so the colour is already gone. What is left is a
                    // brightness, and showing it as grey is the honest reading.
                    float grey = dot(colour.rgb, uChannelMix);
                    gl_FragColor = vec4(grey, grey, grey, colour.a);
                } else {
                    gl_FragColor = colour;
                }
            }
        """
    }
}
