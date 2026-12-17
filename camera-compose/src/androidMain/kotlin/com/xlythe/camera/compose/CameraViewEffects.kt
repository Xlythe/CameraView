package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.graphics.RectF
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.gl.FrameRenderer
import com.xlythe.view.camera.gl.GlFrame
import com.xlythe.view.camera.gl.Look as GlLook
import com.xlythe.view.camera.gl.LookFilter
import com.xlythe.view.camera.gl.RecordingInset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * What the session draws on [view]'s frames, through one renderer, since camera-view takes one:
 * the look, through camera-view's own [LookFilter], and the overlays over it. camera-view draws
 * every frame through the renderer on its way to the preview, the recording and the pictures on
 * each backend, the right way up as each shows it, so the overlays land at the same place in
 * each. With neither, the renderer comes off, so the frames go to each as they do without one.
 */
internal class CameraViewEffects(
    /** The view the effects are drawn on. */
    private val view: CameraView,
    /** Called on the main thread once the view draws effects or stops, as its support may change. */
    private val onChanged: () -> Unit,
) {
    /** The main thread, where the view is changed. */
    private val main = Handler(Looper.getMainLooper())

    /** Draws the effects into every frame while there are any. */
    private val renderer = EffectsRenderer()

    /** Whether a look grades the frames now. Main thread only. */
    private var grading = false

    /** Whether any overlay is drawn now. Main thread only. */
    private var overlaid = false

    /** Whether a second camera's inset is drawn now. Main thread only. */
    private var insetting = false

    /** What the second camera's preview is read into, for the renderer to draw. */
    val insetPictures: RecordingInset
        get() = renderer.insetPictures

    /** Whether [release] has run, after which nothing is put on the view. Main thread only. */
    private var released = false

    /** Tells the overlays the view's shape as it's laid out. */
    private val layout = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
        renderer.overlays.shape = shapeOf(right - left, bottom - top)
    }

    init {
        view.addOnLayoutChangeListener(layout)
        renderer.overlays.shape = shapeOf(view.width, view.height)
    }

    /** Grades the frames with [look] from the next frame on, or not at all for null. */
    @MainThread
    fun setLook(look: GlLook?) {
        if (released) return
        renderer.filter.setLook(look)
        grading = look != null
        install()
    }

    /** Draws [overlays] over the frames from the next frame on, the first at the bottom. */
    @AnyThread
    fun setOverlays(overlays: List<CameraOverlay>) {
        main.post {
            if (released) return@post
            // Copied now, as the overlay's picture is read as it's set, into a bitmap GL can read.
            renderer.overlays.set(
                overlays.map { DrawnOverlay(it.image.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false), it) })
            overlaid = overlays.isNotEmpty()
            install()
        }
    }

    /**
     * Draws the second camera's pictures, as [insetPictures] takes them, into [bounds], fractions
     * of what the viewfinder shows, from the next frame on; or none for null.
     */
    @MainThread
    fun setInset(bounds: Rect?) {
        if (released) return
        renderer.insetBounds = bounds
        insetting = bounds != null
        install()
    }

    /** Takes the renderer off the view, for good. */
    @MainThread
    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
        view.removeOnLayoutChangeListener(layout)
        view.setFrameRenderer(null)
    }

    /** Puts the renderer on the view while it draws anything, and takes it off otherwise. */
    @MainThread
    private fun install() {
        val wanted = if (grading || overlaid || insetting) renderer else null
        if (view.frameRenderer !== wanted) view.setFrameRenderer(wanted)
        onChanged()
        // A device whose GL won't start says so only once the renderer has tried.
        main.postDelayed(onChanged, GL_START_MILLIS)
    }

    private companion object {
        /** How long a renderer's first frames take to show whether GL runs on the device. */
        const val GL_START_MILLIS = 1_000L

        /** A [width] x [height] view's width over its height, or 0 before it's laid out. */
        fun shapeOf(width: Int, height: Int): Float = if (width > 0 && height > 0) width / height.toFloat() else 0f
    }
}

/**
 * The part of a [width] x [height] output the viewfinder shows, in fractions of it, for a view
 * [shape] wide for each unit high: its middle, cut to the view's shape, as camera-view fills its
 * view with the preview and cuts each capture to what the view shows. All of it for a shape of
 * 0, before the view's laid out.
 */
internal fun shownPart(width: Int, height: Int, shape: Float): Rect {
    if (shape <= 0f || width <= 0 || height <= 0) return Rect(0f, 0f, 1f, 1f)
    val output = width / height.toFloat()
    return if (output > shape) {
        val across = shape / output
        Rect((1f - across) / 2f, 0f, (1f + across) / 2f, 1f)
    } else {
        val down = output / shape
        Rect(0f, (1f - down) / 2f, 1f, (1f + down) / 2f)
    }
}

/** An overlay as the GL thread draws it: its picture, copied as it was set, and where it goes. */
internal class DrawnOverlay(
    /** The picture, an ARGB_8888 bitmap of its own. */
    val bitmap: Bitmap,
    /** Where it goes and how opaque. */
    val overlay: CameraOverlay,
)

/**
 * The look, then a second camera's inset, then each overlay, into every frame, as
 * [RecordingInset][com.xlythe.camera.compose.RecordingInset] orders them. Every method but
 * [OverlayDrawer.set] runs on camera-view's render thread with its context current.
 */
internal class EffectsRenderer : FrameRenderer {
    /** Grades the frame while a look is set; draws nothing without one. */
    val filter = LookFilter()

    /** Draws the overlays over the frame. */
    val overlays = OverlayDrawer()

    /**
     * The second camera's latest picture, which camera-view reads from its preview, drawn over
     * the graded frame. Its own bounds go unused: it's drawn where [insetBounds] says.
     */
    val insetPictures = RecordingInset(RectF(0f, 0f, 1f, 1f))

    /** Where the inset goes, as fractions of what the viewfinder shows, or null for nowhere. */
    @Volatile
    var insetBounds: Rect? = null

    /** The inset's bounds in the frame, reused from frame to frame. */
    private val insetInFrame = RectF()

    @WorkerThread
    override fun onDrawFrame(frame: GlFrame): Boolean {
        if (!filter.onDrawFrame(frame)) frame.drawCameraFrame()
        insetBounds?.let { bounds ->
            // Placed in what the viewfinder shows, as the overlays are, so the preview and the
            // recording show it at the same place.
            val shown = shownPart(frame.width, frame.height, overlays.shape)
            insetInFrame.set(
                shown.left + bounds.left * shown.width, shown.top + bounds.top * shown.height,
                shown.left + bounds.right * shown.width, shown.top + bounds.bottom * shown.height)
            insetPictures.drawOver(frame.width, frame.height, insetInFrame)
        }
        overlays.draw(frame.width, frame.height)
        return true
    }

    @WorkerThread
    override fun onRendererStarted() {
        filter.onRendererStarted()
        insetPictures.onRendererStarted()
        overlays.start()
    }

    @WorkerThread
    override fun onRendererStopped() {
        filter.onRendererStopped()
        insetPictures.onRendererStopped()
        overlays.stop()
    }
}

/**
 * Draws overlays over whatever the frame holds already, each its picture stretched over its
 * bounds, which are fractions of the part of the output the viewfinder shows, top left first, as
 * a frame is drawn the right way up. Their pictures go to GL as they're first drawn, and again
 * after the context is made anew.
 */
internal class OverlayDrawer {
    /**
     * The view's width over its height, which says what part of each output it shows, or 0
     * before it's laid out. Set from the main thread; read on the GL thread.
     */
    @Volatile
    var shape: Float = 0f

    /** Overlays set and not yet taken up by the GL thread, which takes them as it draws. */
    private val pending = AtomicReference<List<DrawnOverlay>?>(null)

    /** The overlays drawn now. GL thread only. */
    private var drawn: List<DrawnOverlay> = emptyList()

    /** A texture for each of [drawn], or none before their pictures are uploaded. GL thread only. */
    private var textures = IntArray(0)

    /** The program that draws a picture, or 0 before [start] and after [stop]. GL thread only. */
    private var program = 0

    /** Where the program takes each corner's place on the frame. */
    private var positionHandle = 0

    /** Where the program takes each corner's place on the picture. */
    private var coordinateHandle = 0

    /** Where the program takes the picture. */
    private var textureHandle = 0

    /** Where the program takes how opaque the picture is. */
    private var alphaHandle = 0

    /** Each corner's place on the frame and on the picture, four floats a corner. GL thread only. */
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(CORNERS * FLOATS_PER_CORNER * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    /** Draws [overlays] from the next frame on, the first at the bottom. Any thread. */
    @AnyThread
    fun set(overlays: List<DrawnOverlay>) {
        pending.set(overlays)
    }

    /** Builds the program, once the context exists. */
    @WorkerThread
    fun start() {
        program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) return
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        coordinateHandle = GLES20.glGetAttribLocation(program, "aTextureCoordinate")
        textureHandle = GLES20.glGetUniformLocation(program, "uTexture")
        alphaHandle = GLES20.glGetUniformLocation(program, "uAlpha")
        // A new context has none of the pictures uploaded to the last.
        textures = IntArray(0)
    }

    /** Lets go of the program and the pictures' textures, before the context goes. */
    @WorkerThread
    fun stop() {
        if (textures.isNotEmpty()) GLES20.glDeleteTextures(textures.size, textures, 0)
        textures = IntArray(0)
        if (program != 0) GLES20.glDeleteProgram(program)
        program = 0
    }

    /** Draws the overlays over a [width] x [height] frame. */
    @WorkerThread
    fun draw(width: Int, height: Int) {
        pending.getAndSet(null)?.let { replace(it) }
        if (drawn.isEmpty() || program == 0) return
        if (textures.size != drawn.size) upload()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glEnable(GLES20.GL_BLEND)
        // The pictures' alpha is multiplied in as GL takes a bitmap.
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(textureHandle, 0)
        val shown = shownPart(width, height, shape)
        for (i in drawn.indices) {
            val overlay = drawn[i].overlay
            place(overlay.bounds, shown)
            GLES20.glUniform1f(alphaHandle, overlay.alpha)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
            val stride = FLOATS_PER_CORNER * Float.SIZE_BYTES
            vertices.position(0)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, stride, vertices)
            GLES20.glEnableVertexAttribArray(positionHandle)
            vertices.position(2)
            GLES20.glVertexAttribPointer(coordinateHandle, 2, GLES20.GL_FLOAT, false, stride, vertices)
            GLES20.glEnableVertexAttribArray(coordinateHandle)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, CORNERS)
        }
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(coordinateHandle)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(0)
    }

    /** Draws [overlays] from now on, letting go of the textures of those before. */
    @WorkerThread
    private fun replace(overlays: List<DrawnOverlay>) {
        if (textures.isNotEmpty()) GLES20.glDeleteTextures(textures.size, textures, 0)
        textures = IntArray(0)
        drawn = overlays
    }

    /** Uploads each overlay's picture to a texture of its own. */
    @WorkerThread
    private fun upload() {
        textures = IntArray(drawn.size)
        GLES20.glGenTextures(textures.size, textures, 0)
        for (i in drawn.indices) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, drawn[i].bitmap, 0)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /**
     * Puts the corners at [bounds] of the [shown] part of the frame, whose top is up in GL's
     * space, and the picture's top row, which GL takes first, at the top.
     */
    private fun place(bounds: Rect, shown: Rect) {
        val left = (shown.left + bounds.left * shown.width) * 2f - 1f
        val right = (shown.left + bounds.right * shown.width) * 2f - 1f
        val top = 1f - (shown.top + bounds.top * shown.height) * 2f
        val bottom = 1f - (shown.top + bounds.bottom * shown.height) * 2f
        vertices.position(0)
        vertices.put(floatArrayOf(
            left, top, 0f, 0f,
            right, top, 1f, 0f,
            left, bottom, 0f, 1f,
            right, bottom, 1f, 1f,
        ))
    }

    private companion object {
        /** The corners of a picture, drawn as a strip of two triangles. */
        const val CORNERS = 4

        /** Floats a corner takes: its place on the frame, then on the picture. */
        const val FLOATS_PER_CORNER = 4

        /** Passes each corner's places on. */
        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTextureCoordinate;
            varying vec2 vTextureCoordinate;
            void main() {
                gl_Position = aPosition;
                vTextureCoordinate = aTextureCoordinate;
            }
        """

        /** The picture, premultiplied as GL took it, made as opaque as the overlay says. */
        const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTextureCoordinate;
            uniform sampler2D uTexture;
            uniform float uAlpha;
            void main() {
                gl_FragColor = texture2D(uTexture, vTextureCoordinate) * uAlpha;
            }
        """

        /** The two shaders linked, or 0 where the driver refuses either. */
        fun linkProgram(vertexSource: String, fragmentSource: String): Int {
            val vertex = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
            val fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
            if (vertex == 0 || fragment == 0) return 0
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            if (linked[0] != 0) return program
            GLES20.glDeleteProgram(program)
            return 0
        }

        /** [source] compiled as a shader of [type], or 0 where the driver refuses it. */
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] != 0) return shader
            GLES20.glDeleteShader(shader)
            return 0
        }
    }
}
