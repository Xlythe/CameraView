package com.xlythe.camera.compose

import android.opengl.GLES20
import androidx.annotation.AnyThread
import androidx.annotation.WorkerThread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * A look drawn through its [LookTable], over a frame something else drew first: what's drawn goes
 * into a canvas of the frame's size, and the canvas onto the frame through the table, read
 * between its samples as every platform reads it. camera-view's [com.xlythe.view.camera.gl.LookFilter]
 * reads the camera's own texture, so this is what grades a frame a background was drawn into.
 *
 * Every method but [set] runs on the render thread with its context current. Canvases are kept
 * for the sizes drawn lately, since the preview, a recording and a picture each draw at their
 * own, and let go of once unused for a while; a new context has none of the last's.
 */
internal class TableLook {
    /** The table set and not yet taken up by the GL thread, wrapped so null can be pending too. */
    private val pending = AtomicReference<Pending?>(null)

    /** The table drawn now, or null for none. GL thread only. */
    private var table: LookTable? = null

    /** The table's texture, or 0 before it's uploaded. GL thread only. */
    private var tableTexture = 0

    /** The program, or 0 before [start], after [stop], or where the driver refused it. */
    private var program = 0

    /** Where the program takes each corner's place on the frame. */
    private var positionHandle = 0

    /** Where the program takes each corner's place on the canvas. */
    private var coordinateHandle = 0

    /** Where the program takes the canvas. */
    private var canvasHandle = 0

    /** Where the program takes the table. */
    private var tableHandle = 0

    /** The canvases kept, by size. GL thread only. */
    private val canvases = CanvasCache<Canvas>(
        make = ::makeCanvas,
        release = { canvas ->
            GLES20.glDeleteFramebuffers(1, intArrayOf(canvas.framebuffer), 0)
            GLES20.glDeleteTextures(1, intArrayOf(canvas.texture), 0)
        },
    )

    /** The quad over the whole frame: each corner's place on it, then on the canvas. */
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD).position(0) }

    /** Whether a table grades the frames now. GL thread only. */
    val grades: Boolean
        @WorkerThread get() {
            pending.getAndSet(null)?.let { replace(it.table) }
            return table != null && program != 0
        }

    /** Grades with [table] from the next frame on, or not at all for null. Any thread. */
    @AnyThread
    fun set(table: LookTable?) {
        pending.set(Pending(table))
    }

    /** Builds the program, once the context exists. */
    @WorkerThread
    fun start() {
        // A new context has none of the last one's textures or framebuffers.
        tableTexture = 0
        canvases.forget()
        program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) return
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        coordinateHandle = GLES20.glGetAttribLocation(program, "aTextureCoordinate")
        canvasHandle = GLES20.glGetUniformLocation(program, "uCanvas")
        tableHandle = GLES20.glGetUniformLocation(program, "uTable")
    }

    /** Lets go of everything made on the context, before it goes. */
    @WorkerThread
    fun stop() {
        canvases.clear()
        if (tableTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(tableTexture), 0)
        tableTexture = 0
        if (program != 0) GLES20.glDeleteProgram(program)
        program = 0
    }

    /**
     * Has [draw] draw a [width] x [height] frame into a canvas, then draws the canvas through the
     * table onto the framebuffer bound before. Returns false, having drawn nothing, where the
     * canvas can't be made, so the caller draws the frame some other way.
     */
    @WorkerThread
    fun drawGraded(width: Int, height: Int, draw: () -> Unit): Boolean {
        val table = table ?: return false
        if (program == 0 || width <= 0 || height <= 0) return false
        val canvas = canvases.take(width, height) ?: return false
        if (tableTexture == 0) tableTexture = upload(table)
        val bound = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, bound, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, canvas.framebuffer)
        GLES20.glViewport(0, 0, width, height)
        draw()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bound[0])
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, canvas.texture)
        GLES20.glUniform1i(canvasHandle, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tableTexture)
        GLES20.glUniform1i(tableHandle, 1)
        val stride = FLOATS_PER_CORNER * Float.SIZE_BYTES
        quad.position(0)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, stride, quad)
        GLES20.glEnableVertexAttribArray(positionHandle)
        quad.position(2)
        GLES20.glVertexAttribPointer(coordinateHandle, 2, GLES20.GL_FLOAT, false, stride, quad)
        GLES20.glEnableVertexAttribArray(coordinateHandle)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, CORNERS)
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(coordinateHandle)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glUseProgram(0)
        canvases.drew()
        return true
    }

    /** Grades with [table] from now on, letting go of the last one's texture. */
    @WorkerThread
    private fun replace(table: LookTable?) {
        if (tableTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(tableTexture), 0)
        tableTexture = 0
        this.table = table
        if (table == null) canvases.clear()
    }

    /** A canvas of [width] x [height], or null where the driver won't make one. */
    @WorkerThread
    private fun makeCanvas(width: Int, height: Int): Canvas? {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE, null)
        clampedLinear()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glGenFramebuffers(1, ids, 0)
        val framebuffer = ids[0]
        val bound = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, bound, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D,
            texture, 0)
        val complete = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bound[0])
        if (complete) return Canvas(framebuffer, texture)
        GLES20.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
        return null
    }

    /**
     * [table]'s samples as a texture [LookTable.SIZE] slices of blue wide, each a slice of red
     * across and green down, which the shader reads between its samples.
     */
    @WorkerThread
    private fun upload(table: LookTable): Int {
        val size = LookTable.SIZE
        val texels = ByteBuffer.allocateDirect(size * size * size * BYTES_PER_TEXEL).order(ByteOrder.nativeOrder())
        val values = table.values
        for (green in 0 until size) {
            for (blue in 0 until size) {
                for (red in 0 until size) {
                    val at = ((blue * size + green) * size + red) * 3
                    for (channel in 0 until 3) {
                        texels.put((values[at + channel] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte())
                    }
                    texels.put(OPAQUE)
                }
            }
        }
        texels.position(0)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, size * size, size, 0, GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE, texels)
        clampedLinear()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return ids[0]
    }

    /** Has the bound texture read between its texels and hold its edges. */
    private fun clampedLinear() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    /** A table set, or none, waiting for the GL thread. */
    private class Pending(
        /** The table, or null for none. */
        val table: LookTable?,
    )

    /** A framebuffer drawn into and the texture behind it. */
    private class Canvas(
        /** The framebuffer. */
        val framebuffer: Int,
        /** Its texture. */
        val texture: Int,
    )

    private companion object {
        /** The corners of the quad, drawn as a strip of two triangles. */
        const val CORNERS = 4

        /** Floats a corner takes: its place on the frame, then on the canvas. */
        const val FLOATS_PER_CORNER = 4

        /** Bytes in an RGBA texel. */
        const val BYTES_PER_TEXEL = 4

        /** An opaque alpha. */
        const val OPAQUE: Byte = -1

        /** The quad: the canvas's texels land on the frame's pixels where they were drawn. */
        val QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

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

        /**
         * The canvas through the table, red and green read between texels within a slice of
         * blue, and the two slices either side mixed, as [trilinear] reads the table. High
         * precision where the device has it: the table is 1089 texels wide, read to the half
         * texel, finer than medium precision resolves.
         */
        val FRAGMENT_SHADER = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTextureCoordinate;
            uniform sampler2D uCanvas;
            uniform sampler2D uTable;
            void main() {
                float size = ${LookTable.SIZE}.0;
                vec3 c = clamp(texture2D(uCanvas, vTextureCoordinate).rgb, 0.0, 1.0) * (size - 1.0);
                float slice = min(floor(c.b), size - 2.0);
                float x = (c.r + 0.5) / (size * size);
                float y = (c.g + 0.5) / size;
                vec3 low = texture2D(uTable, vec2(x + slice / size, y)).rgb;
                vec3 high = texture2D(uTable, vec2(x + (slice + 1.0) / size, y)).rgb;
                gl_FragColor = vec4(mix(low, high, c.b - slice), 1.0);
            }
        """
    }
}

/**
 * Offscreen canvases by size, made as a size is first drawn and kept while it's drawn now and
 * then: a preview, a recording and a picture each draw at their own size, a frame of one between
 * frames of another. One not drawn for [IDLE_DRAWS] draws of the others is let go of, and so is
 * the least lately drawn past [MOST]. A canvas the size of a picture is let go of in a moment.
 */
internal class CanvasCache<T : Any>(
    /** Makes a canvas of a width and a height, or null where it can't. */
    private val make: (Int, Int) -> T?,
    /** Lets go of a canvas. */
    private val release: (T) -> Unit,
) {
    /** The canvases kept, the least lately drawn first, by their width and height. */
    private val kept = LinkedHashMap<Long, Kept<T>>(MOST + 1, 0.75f, true)

    /** The draws so far, which a canvas's last draw is counted against. */
    private var draws = 0L

    /** How many canvases are kept. */
    val size: Int get() = kept.size

    /** The canvas for a [width] x [height] frame: kept, or made now. */
    fun take(width: Int, height: Int): T? {
        val key = width.toLong() shl Int.SIZE_BITS or (height.toLong() and 0xFFFFFFFFL)
        val found = kept[key]
        if (found != null) {
            found.lastDraw = draws
            return found.canvas
        }
        val made = make(width, height) ?: return null
        kept[key] = Kept(made, draws)
        while (kept.size > MOST) {
            val eldest = kept.entries.first()
            kept.remove(eldest.key)
            release(eldest.value.canvas)
        }
        return made
    }

    /** Counts a draw, letting go of canvases not drawn for a while. */
    fun drew() {
        draws++
        val idle = kept.entries.filter { draws - it.value.lastDraw > IDLE_DRAWS }
        for (entry in idle) {
            kept.remove(entry.key)
            release(entry.value.canvas)
        }
    }

    /** Lets go of every canvas. */
    fun clear() {
        for (canvas in kept.values) release(canvas.canvas)
        kept.clear()
    }

    /** Forgets every canvas without letting go of it, as a new context has none of them. */
    fun forget() {
        kept.clear()
    }

    /** A canvas kept, and the draw it was last drawn at. */
    private class Kept<T>(
        /** The canvas. */
        val canvas: T,
        /** The draw it was last drawn at. */
        var lastDraw: Long,
    )

    internal companion object {
        /** The most canvases kept: the preview's, a recording's and a picture's. */
        const val MOST = 3

        /** The draws of other sizes a canvas is kept through: a few seconds of frames. */
        const val IDLE_DRAWS = 90L
    }
}
