package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A picture's pixels: [width] by [height], each 0xAARRGGBB, row by row from the top left. */
internal class Pixels(
    /** Pixels across. */
    val width: Int,
    /** Pixels down. */
    val height: Int,
    /** The pixels. */
    val argb: IntArray,
)

/**
 * An open camera of one platform's, as [CaptureScene] is, which also shows what its preview draws
 * and reads back what it captured, each in its platform's own way, for [LookContract].
 */
internal interface LookScene : CaptureScene {
    /** What the preview draws now, as the newest frame it has. */
    suspend fun previewPixels(): Pixels

    /** The picture at [path], decoded as an app's viewer decodes it. */
    fun picturePixels(path: String): Pixels

    /** A frame from the middle of the recording at [path], decoded as a player decodes it. */
    fun recordingPixels(path: String): Pixels

    /** Says what a test measured, as numbers, for the run's log. */
    fun report(test: String, vararg fields: Pair<String, Any?>)
}

/**
 * What a look does on every platform, the same on each: it colours the preview, and every picture
 * and recording looks as the preview does. Each is read as an app would get it: the preview as
 * it's drawn, the files as a viewer or player decodes them. The checks hold whatever the camera
 * sees, a dark room or a moving scene included: one look makes every pixel one colour, one takes
 * all colour out, and one swaps red and blue over set levels, which the captures have to agree
 * with the preview on.
 * Overlays land at the same place, the same way round and as opaque, in the preview and every
 * capture.
 * Each checks the preview, then a picture, then a recording, so a platform that can't record
 * still has the first two checked.
 */
abstract class LookContract {
    /** Opens a camera on this platform's session, runs [test] on it, and closes everything. */
    internal abstract fun withLookCamera(test: suspend LookScene.() -> Unit)

    /** A look whose table makes every colour one colour fills the preview and every capture. */
    @Test
    fun aLookFillsThePreviewAndEveryCaptureAlike() = withLookCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.look)
        session.setLook(Look(lut = ColorLut.parseCube(constantCube(TARGET))))
        stream(SETTLE_MILLIS)

        for (what in CAPTURES) {
            val pixels = capture(what, "constant")
            val mean = pixels.mean()
            val off = pixels.offFrom(TARGET)
            report(
                "constant", "of" to what, "mean" to mean.levels(), "target" to TARGET.levels(),
                "p95Off" to off)
            val tolerance = if (what == "recording") RECORDING_LEVELS else PICTURE_LEVELS
            assertTrue(off <= tolerance, "$what: 95% of pixels within $tolerance of ${TARGET.levels()}, not $off")
        }
    }

    /** A look that takes the colour out takes it out of the preview and every capture. */
    @Test
    fun aGreyLookIsGreyInThePreviewAndEveryCapture() = withLookCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.look)
        session.setLook(Look(GREY))
        stream(SETTLE_MILLIS)

        for (what in CAPTURES) {
            val pixels = capture(what, "grey")
            val chroma = pixels.chroma()
            report("grey", "of" to what, "p95Chroma" to chroma, "mean" to pixels.mean().levels())
            val tolerance = if (what == "recording") RECORDING_LEVELS else PICTURE_LEVELS
            assertTrue(chroma <= tolerance, "$what: 95% of pixels within $tolerance levels of grey, not $chroma")
        }

        session.setLook(null)
        stream(SETTLE_MILLIS)
        report("grey", "of" to "preview without the look", "p95Chroma" to previewPixels().centre().chroma())
    }

    /**
     * A look that swaps red and blue over set levels colours the preview and the captures alike:
     * each capture's colour is the preview's, not the colour the camera saw. The levels keep red
     * and blue apart in a dark scene, and check that a matrix's offsets mean the same everywhere.
     */
    @Test
    fun theCapturesMatchThePreviewUnderALook() = withLookCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.look)
        session.setLook(Look(SWAPPED))
        stream(SETTLE_MILLIS)

        val shown = capture("preview", "swapped").mean()
        report("swapped", "of" to "preview", "mean" to shown.levels())
        for (what in CAPTURES.drop(1)) {
            val mean = capture(what, "swapped").mean()
            val matched = distance(mean, shown)
            val unswapped = distance(mean, floatArrayOf(shown[2], shown[1], shown[0]))
            report(
                "swapped", "of" to what, "mean" to mean.levels(), "previewMean" to shown.levels(),
                "offPreview" to matched, "offUnswapped" to unswapped)
            assertTrue(matched <= MEAN_LEVELS, "$what's mean ${mean.levels()} is the preview's ${shown.levels()}")
            // Where the scene's red and blue differ enough to tell, the swap is the preview's.
            if (abs(shown[0] - shown[2]) * 255 > 2 * MEAN_LEVELS) {
                assertTrue(matched < unswapped, "$what is swapped as the preview is")
            }
        }
    }

    /**
     * Overlays over a grey look land where they're set in the preview and in every capture, the
     * same way round: a picture whose left half is magenta and right half yellow, so a turn or a
     * mirror shows, and white at half strength, which has to come out half way to white.
     */
    @Test
    fun overlaysLandAtTheSamePlaceInThePreviewAndEveryCapture() = withLookCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.overlays)
        // A grey scene, so whatever isn't grey is an overlay.
        session.setLook(Look(lut = ColorLut.parseCube(constantCube(MID_GREY))))
        session.setOverlays(listOf(
            CameraOverlay(halves(), HALVES),
            CameraOverlay(white(), TRANSLUCENT, alpha = 0.5f),
        ))
        stream(SETTLE_MILLIS)

        for (what in CAPTURES) {
            val pixels = captureWhole(what, "overlaid")
            val magenta = pixels.boundsOf(::isMagenta)
            val yellow = pixels.boundsOf(::isYellow)
            val translucent = pixels.within(inset(TRANSLUCENT)).mean()
            report(
                "overlaid", "of" to what, "size" to "${pixels.width}x${pixels.height}",
                "magenta" to magenta?.fractions(), "yellow" to yellow?.fractions(),
                "translucent" to translucent.levels(),
                "magentaOff" to magenta?.let { offBy(it, LEFT_HALF) },
                "yellowOff" to yellow?.let { offBy(it, RIGHT_HALF) })
            assertTrue(magenta != null && offBy(magenta, LEFT_HALF) <= EDGE, "$what: magenta at $LEFT_HALF, not $magenta")
            assertTrue(yellow != null && offBy(yellow, RIGHT_HALF) <= EDGE, "$what: yellow at $RIGHT_HALF, not $yellow")
            val tolerance = if (what == "recording") RECORDING_LEVELS.toFloat() else MEAN_LEVELS
            val off = distance(translucent, HALF_WHITE)
            assertTrue(off <= tolerance, "$what: half white over grey is ${HALF_WHITE.levels()}, not ${translucent.levels()}")
        }

        session.setOverlays(emptyList())
        stream(SETTLE_MILLIS)
        val cleared = previewPixels()
        assertTrue(cleared.boundsOf(::isMagenta) == null, "the overlays come off the preview")
    }

    /**
     * An opaque overlay covers whatever the camera sees, with no look, in the preview and every
     * capture: all of it plainly its colours. The preview and pictures keep them to a JPEG's
     * levels; a recording's go through its platform's YUV matrices, which move colours this
     * saturated further than [RECORDING_LEVELS], so it's held to being plainly them.
     */
    @Test
    fun anOverlayAloneCoversWhateverTheCameraSees() = withLookCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.overlays)
        session.setOverlays(listOf(CameraOverlay(halves(), HALVES)))
        stream(SETTLE_MILLIS)

        for (what in CAPTURES) {
            val pixels = captureWhole(what, "alone")
            val left = pixels.within(inset(LEFT_HALF))
            val right = pixels.within(inset(RIGHT_HALF))
            val magenta = left.share(::isMagenta)
            val yellow = right.share(::isYellow)
            report(
                "alone", "of" to what, "left" to left.mean().levels(), "right" to right.mean().levels(),
                "magentaShare" to magenta, "yellowShare" to yellow)
            assertTrue(magenta >= 0.99f, "$what: the left is magenta, not ${left.mean().levels()}")
            assertTrue(yellow >= 0.99f, "$what: the right is yellow, not ${right.mean().levels()}")
            if (what != "recording") {
                assertTrue(distance(left.mean(), MAGENTA) <= MEAN_LEVELS, "$what: magenta is ${left.mean().levels()}")
                assertTrue(distance(right.mean(), YELLOW) <= MEAN_LEVELS, "$what: yellow is ${right.mean().levels()}")
            }
        }
    }

    /** The middle of the preview, or of a picture or recording made now, named after [test]. */
    private suspend fun LookScene.capture(what: String, test: String): Pixels = captureWhole(what, test).centre()

    /** All of the preview, or of a picture or recording made now, named after [test]. */
    private suspend fun LookScene.captureWhole(what: String, test: String): Pixels = when (what) {
        "preview" -> previewPixels()
        "picture" -> picturePixels(takePicture("$test.jpg"))
        else -> recordingPixels(record("$test.video"))
    }

    /** Takes a picture into a new file called [name], and returns its path. */
    private suspend fun LookScene.takePicture(name: String): String {
        val path = file(name)
        session.takePicture(MediaDestination.File(path), PictureOptions(FlashMode.OFF))
        return path
    }

    /** Records into a new file called [name] for a moment, and returns its path. */
    private suspend fun LookScene.record(name: String): String {
        val path = file(name)
        val recording = session.startRecording(MediaDestination.File(path), RecordingOptions(audio = false))
        stream(RECORD_MILLIS)
        recording.stop()
        return path
    }

    private companion object {
        /** How long a look has to reach the frames, and a camera's exposure to settle. */
        const val SETTLE_MILLIS = 1_000L

        /** How long a recording records. */
        const val RECORD_MILLIS = 1_500L

        /**
         * How far a pixel of the preview or a picture may be from what the look makes it, in
         * levels: what a JPEG and a screen's conversions move a flat colour by.
         */
        const val PICTURE_LEVELS = 6

        /**
         * How far a recording's pixel may be: its colour goes through 4:2:0 YUV and a video
         * codec, both ways, whose matrices and ranges move a colour further than a picture's.
         */
        const val RECORDING_LEVELS = 12

        /** How far a capture's mean colour may be from the preview's, in levels. */
        const val MEAN_LEVELS = 12f

        /** The colour the constant look makes everything. */
        val TARGET = floatArrayOf(0.2f, 0.6f, 0.9f)

        /** Black and white. */
        val GREY = ColorMatrix().apply { setToSaturation(0f) }

        /** What each test reads, in the order it reads them. */
        val CAPTURES = listOf("preview", "picture", "recording")

        /**
         * Red and blue swapped at a quarter of their strength, over 80 levels for red, 40 for
         * green and 10 for blue. A scene that moves between the preview and a capture moves its
         * colour a quarter as far, and red stays well apart from blue whatever the scene.
         */
        val SWAPPED = ColorMatrix(floatArrayOf(
            0f, 0f, 0.25f, 0f, 80f,
            0f, 0.25f, 0f, 0f, 40f,
            0.25f, 0f, 0f, 0f, 10f,
            0f, 0f, 0f, 1f, 0f,
        ))

        /** Grey half way, which the overlays' test makes the scene. */
        val MID_GREY = floatArrayOf(0.5f, 0.5f, 0.5f)

        /** Magenta, the overlay's left half. */
        val MAGENTA = floatArrayOf(1f, 0f, 1f)

        /** Yellow, the overlay's right half. */
        val YELLOW = floatArrayOf(1f, 1f, 0f)

        /** White at half strength over [MID_GREY]. */
        val HALF_WHITE = floatArrayOf(0.75f, 0.75f, 0.75f)

        /** Where the magenta and yellow overlay goes: high and left, so a turn or a mirror moves it. */
        val HALVES = Rect(0.1f, 0.15f, 0.5f, 0.45f)

        /** Where its magenta half lands. */
        val LEFT_HALF = Rect(0.1f, 0.15f, 0.3f, 0.45f)

        /** Where its yellow half lands. */
        val RIGHT_HALF = Rect(0.3f, 0.15f, 0.5f, 0.45f)

        /** Where the half-strength white goes. */
        val TRANSLUCENT = Rect(0.6f, 0.55f, 0.9f, 0.85f)

        /**
         * How far an overlay's edge may land from where it's set, as a fraction of the picture
         * across or down: a few pixels of a codec's blur and a scaler's rounding.
         */
        const val EDGE = 0.03f

        /** A picture whose left half is magenta and right half yellow. */
        fun halves(): ImageBitmap = ImageBitmap(64, 32).also { image ->
            val canvas = Canvas(image)
            canvas.drawRect(0f, 0f, 32f, 32f, Paint().apply { color = Color.Magenta })
            canvas.drawRect(32f, 0f, 64f, 32f, Paint().apply { color = Color.Yellow })
        }

        /** A white picture. */
        fun white(): ImageBitmap = ImageBitmap(16, 16).also { image ->
            Canvas(image).drawRect(0f, 0f, 16f, 16f, Paint().apply { color = Color.White })
        }

        /** Whether a pixel is plainly magenta. */
        fun isMagenta(pixel: Int): Boolean {
            val c = channels(pixel)
            return c[0] > 0.75f && c[1] < 0.3f && c[2] > 0.75f
        }

        /** Whether a pixel is plainly yellow. */
        fun isYellow(pixel: Int): Boolean {
            val c = channels(pixel)
            return c[0] > 0.75f && c[1] > 0.75f && c[2] < 0.3f
        }

        /** The middle three fifths of [rect] across and down, away from its edges. */
        fun inset(rect: Rect): Rect = Rect(
            rect.left + rect.width / 5, rect.top + rect.height / 5,
            rect.right - rect.width / 5, rect.bottom - rect.height / 5)

        /** The pixels within [fractions] of the picture across and down. */
        fun Pixels.within(fractions: Rect): Pixels {
            val left = (fractions.left * width).roundToInt()
            val top = (fractions.top * height).roundToInt()
            val w = ((fractions.right * width).roundToInt() - left).coerceAtLeast(1)
            val h = ((fractions.bottom * height).roundToInt() - top).coerceAtLeast(1)
            return Pixels(w, h, IntArray(w * h) { argb[(top + it / w) * width + left + it % w] })
        }

        /**
         * The bounds of the pixels [matches] takes, in pixels, or null for none. A pixel with too
         * few like it around is a codec's speck, and left out.
         */
        fun Pixels.boundsOf(matches: (Int) -> Boolean): Rect? {
            val rows = IntArray(height)
            val columns = IntArray(width)
            for (y in 0 until height) for (x in 0 until width) {
                if (matches(argb[y * width + x])) {
                    rows[y]++
                    columns[x]++
                }
            }
            val least = 3
            val top = rows.indexOfFirst { it >= least }
            val left = columns.indexOfFirst { it >= least }
            if (top < 0 || left < 0) return null
            val bottom = rows.indexOfLast { it >= least } + 1
            val right = columns.indexOfLast { it >= least } + 1
            return Rect(left / width.toFloat(), top / height.toFloat(), right / width.toFloat(), bottom / height.toFloat())
        }

        /** The share of the pixels [matches] takes, from 0 to 1. */
        fun Pixels.share(matches: (Int) -> Boolean): Float = argb.count(matches) / argb.size.toFloat()

        /** How far apart two rectangles' edges are at most, as a fraction of the picture. */
        fun offBy(found: Rect, expected: Rect): Float = maxOf(
            abs(found.left - expected.left), abs(found.top - expected.top),
            abs(found.right - expected.right), abs(found.bottom - expected.bottom))

        /** A rectangle of fractions, for a log. */
        fun Rect.fractions(): String =
            listOf(left, top, right, bottom).joinToString(",") { ((it * 1000).roundToInt() / 1000.0).toString() }

        /** A 2x2x2 table that makes every colour [rgb]. */
        fun constantCube(rgb: FloatArray): String = "LUT_3D_SIZE 2\n" + "${rgb[0]} ${rgb[1]} ${rgb[2]}\n".repeat(8)

        /** The middle half of the picture across and down, away from any edge a codec blurs. */
        fun Pixels.centre(): Pixels {
            val left = width / 4
            val top = height / 4
            val w = width / 2
            val h = height / 2
            return Pixels(w, h, IntArray(w * h) { argb[(top + it / w) * width + left + it % w] })
        }

        /** Red, green and blue of a pixel from 0 to 1. */
        fun channels(pixel: Int) = floatArrayOf(
            (pixel shr 16 and 0xFF) / 255f, (pixel shr 8 and 0xFF) / 255f, (pixel and 0xFF) / 255f)

        /** The mean red, green and blue, from 0 to 1. */
        fun Pixels.mean(): FloatArray {
            val sum = DoubleArray(3)
            for (pixel in argb) channels(pixel).forEachIndexed { i, v -> sum[i] += v.toDouble() }
            return FloatArray(3) { (sum[it] / argb.size).toFloat() }
        }

        /** How far from [rgb] 95% of the pixels are, in levels, by their furthest channel. */
        fun Pixels.offFrom(rgb: FloatArray): Int = percentile95 { pixel ->
            val c = channels(pixel)
            (0 until 3).maxOf { abs(c[it] - rgb[it]) }
        }

        /** How far from grey 95% of the pixels are, in levels: their channels' widest spread. */
        fun Pixels.chroma(): Int = percentile95 { pixel ->
            val c = channels(pixel)
            c.max() - c.min()
        }

        /** The 95th percentile of [measure] over the pixels, in levels. */
        fun Pixels.percentile95(measure: (Int) -> Float): Int {
            val values = argb.map(measure).sorted()
            return (values[(values.size * 95 / 100).coerceAtMost(values.size - 1)] * 255).roundToInt()
        }

        /** The furthest channel between two colours, in levels. */
        fun distance(a: FloatArray, b: FloatArray): Float = (0 until 3).maxOf { abs(a[it] - b[it]) } * 255

        /** A colour as levels, for a log. */
        fun FloatArray.levels(): String = joinToString(",") { (it * 255).roundToInt().toString() }
    }
}
