package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import com.xlythe.view.camera.gl.LookFilter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import com.xlythe.view.camera.gl.ColorLut as GlColorLut
import com.xlythe.view.camera.gl.Look as GlLook

/**
 * Draws the session's [Look] through [effects], whose renderer grades every frame with
 * camera-view's own [LookFilter] on its way to the preview, the recording and the pictures on
 * each backend, so a capture looks as the preview does. A look that grades nothing grades no
 * frame, so the camera's frames go to each as they do without one.
 *
 * A look is turned into camera-view's on a thread of its own, since reading a table again takes
 * a moment, and handed over on the main thread. Each look replaces the one before, so a
 * slider's quick changes end on the last.
 */
internal class CameraViewLook(
    /** Draws the looks into the frames. */
    private val effects: CameraViewEffects,
) {
    /** The main thread, where the view is changed. */
    private val main = Handler(Looper.getMainLooper())

    /** Turns looks into camera-view's, one at a time, in the order set. */
    private val converter: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "camera-look").apply { isDaemon = true }
    }

    /** The look last set, which a conversion still under way checks it's still wanted for. */
    @Volatile
    private var wanted: Look? = null

    /** The background last set, which a conversion checks it's still wanted for. */
    @Volatile
    private var wantedBackground: CameraBackground? = null

    /** The table last read again, and camera-view's reading of it. The converter's alone. */
    private var converted: Pair<ColorLut, GlColorLut>? = null

    /** Draws [look] from the next frame on, or the camera's own colours for null. */
    @AnyThread
    fun set(look: Look?) {
        wanted = look
        converter.execute {
            if (wanted !== look) return@execute
            val grading = look?.takeIf { it.grades }
            val drawn = grading?.let(::toCameraView)
            val table = LookTable.of(grading)
            main.post { if (wanted === look) effects.setLook(drawn, table) }
        }
    }

    /**
     * Draws [background] behind the people from the next frame on, or the camera's own for null:
     * its picture read and its look turned into camera-view's here, in the order set.
     */
    @AnyThread
    fun setBackground(background: CameraBackground?) {
        wantedBackground = background
        converter.execute {
            if (wantedBackground !== background) return@execute
            val drawn = background?.let(::toCameraView)
            main.post { if (wantedBackground === background) effects.setBackground(drawn) }
        }
    }

    /** Stops converting, for good. */
    @MainThread
    fun release() {
        wanted = null
        wantedBackground = null
        converter.shutdownNow()
    }

    /** [background] as camera-view draws it. */
    @WorkerThread
    private fun toCameraView(background: CameraBackground): DrawnBackground {
        val bitmap = background.opaquePixels()?.let { pixels ->
            Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        }
        // A look that grades nothing is the camera's own background, drawn through no look.
        val look = background.look?.let { look ->
            if (look.grades) cameraViewLook(look, look.lut?.let(::cameraViewLut)) else GlLook.Builder().build()
        }
        return DrawnBackground(background.rgb, bitmap, look)
    }

    /** [look] as camera-view's, reading its table again only where it's a new one. */
    @WorkerThread
    private fun toCameraView(look: Look): GlLook {
        val lut = look.lut
        val read = lut?.let { wanted ->
            converted?.takeIf { it.first == wanted }?.second ?: cameraViewLut(wanted)
        }
        if (lut != null && read != null) converted = lut to read
        return cameraViewLook(look, read)
    }
}

/**
 * [look] as camera-view's, which means the same: the matrix as its 4x4 one, and [lut], the look's
 * table as camera-view reads it, or null where it has none.
 */
internal fun cameraViewLook(look: Look, lut: GlColorLut?): GlLook {
    val builder = GlLook.Builder().setIntensity(look.intensity)
    look.matrixValues?.let { builder.setColorMatrix(cameraViewMatrix(it)) }
    if (lut != null) builder.setLut(lut)
    return builder.build()
}

/** [lut] as camera-view reads it, from its own `.cube` text, so it holds the very same numbers. */
@WorkerThread
internal fun cameraViewLut(lut: ColorLut): GlColorLut = GlColorLut.fromCube(lut.toCube().byteInputStream())

/**
 * Compose's 4x5 matrix, rows of red, green, blue and alpha with offsets from 0 to 255, as
 * camera-view's 4x4 column-major one on 0 to 1, whose last column is the offsets: the red, green
 * and blue rows alone, and alpha passed through.
 */
internal fun cameraViewMatrix(compose: FloatArray): FloatArray = FloatArray(16).also { m ->
    for (row in 0 until 3) {
        for (column in 0 until 3) m[column * 4 + row] = compose[row * 5 + column]
        m[12 + row] = compose[row * 5 + 4] / 255f
    }
    m[15] = 1f
}
