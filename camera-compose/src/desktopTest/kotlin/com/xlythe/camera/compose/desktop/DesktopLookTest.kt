package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import com.sun.management.OperatingSystemMXBean
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.ColorLut
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FrameOptions
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.LookTable
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.FrameGrade
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.PreparedOverlay
import com.xlythe.camera.compose.media.graded
import com.xlythe.camera.compose.media.ptsOf
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * How the desktop grades a camera's frames with a look: on the CPU, to the level the shared table
 * gives, once a frame for the preview and the captures, never for analysis.
 */
class DesktopLookTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun aGradedFrameIsTheSharedTablesAnswerToTheLevel() {
        val width = 61
        val height = 37
        val stride = width * 4 + 12
        val random = Random(624)
        val source = ByteArray(stride * height).also(random::nextBytes)
        for (look in LOOKS) {
            val grade = FrameGrade(assertNotNull(LookTable.of(look)))
            val target = ByteBuffer.allocateDirect(source.size)
            grade.grade(ByteBuffer.wrap(source), target, stride, width, height)
            val inPlace = ByteBuffer.allocateDirect(source.size).put(source).rewind()
            grade.grade(inPlace, inPlace, stride, width, height)

            val expected = expected(look, source, stride, width, height)
            for (row in 0 until height) {
                for (x in 0 until width * 4) {
                    val at = row * stride + x
                    assertEquals(expected[at], target.get(at), "$look at byte $x of row $row")
                    assertEquals(expected[at], inPlace.get(at), "$look in place at byte $x of row $row")
                }
            }
        }
    }

    @Test
    fun aGradedSampleKeepsItsCapsAndTimesInABufferOfItsOwn() {
        runtime.pipeline(
            "videotestsrc num-buffers=3 pattern=smpte ! video/x-raw,format=BGRA,width=64,height=48 ! " +
                "appsink name=out sync=false",
        ).use { pipeline ->
            check(pipeline.play())
            val sample = assertNotNull(pipeline.appSink("out").pull(5_000_000_000L))
            sample.use {
                val look = LOOKS.first()
                val graded = runtime.graded(sample, FrameGrade(LookTable.of(look)!!), emptyList(), 64, 48)
                graded.use {
                    assertEquals(sample.caps, graded.caps)
                    assertEquals(runtime.ptsOf(sample), runtime.ptsOf(graded))
                    val raw = sample.read { data, length -> data.getByteArray(0, length.toInt()) }
                    val made = graded.read { data, length -> data.getByteArray(0, length.toInt()) }
                    assertContentEquals(expected(look, raw, 64 * 4, 64, 48), made)
                    // The sample graded from is left as it was.
                    assertContentEquals(raw, sample.read { data, length -> data.getByteArray(0, length.toInt()) })
                }
            }
        }
    }

    @Test
    fun thePreviewShowsTheCamerasFrameGradedAndAnalysisReadsItUngraded() {
        PatternStream(320, 240, "pattern=colors").use { camera ->
            val raw = camera.awaitFrame()
            val analysed = AtomicReference<ByteArray?>()
            val look = LOOKS.last()
            camera.preview.look = look
            camera.awaitGraded()
            val started = camera.preview.analysis.start(FrameOptions(FrameFormat.BGRA_8888)) { frame ->
                val plane = frame.planes.single()
                val bytes = ByteArray(plane.size)
                plane.copyTo(bytes)
                analysed.compareAndSet(null, bytes)
            }
            val shown = camera.awaitFrame()
            while (analysed.get() == null) Thread.sleep(10)
            started.close()

            assertContentEquals(expected(look, raw, 320 * 4, 320, 240), shown, "the preview is the frame graded")
            assertContentEquals(raw, analysed.get()!!.copyOf(raw.size), "analysis reads the camera's own frame")

            camera.preview.look = null
            Thread.sleep(SETTLE_MILLIS)
            assertContentEquals(raw, camera.awaitFrame(), "the camera's own colours again")
        }
    }

    /**
     * What grading costs at the desktop's usual preview sizes, at 30 fps: the frames that come
     * through with a look and without one, the milliseconds a frame takes to grade, and the cores
     * the process keeps busy. The frames are BGRA from the source, so nothing else converts them.
     * Then the same with a translucent frame over the whole picture and a sticker over the look.
     * Printed, for the numbers; keeping up is checked. Opt-in, with
     * -Pcameraview.desktop.lookBenchmark, since it measures the machine as much as the code.
     */
    @Test
    fun gradingKeepsUpAt720pAnd1080p() {
        if (System.getProperty("cameraview.desktop.lookBenchmark") == null) return
        val os = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        val cores = Runtime.getRuntime().availableProcessors()
        for ((width, height) in listOf(1280 to 720, 1920 to 1080)) {
            PatternStream(width, height, "pattern=ball").use { camera ->
                val stats = camera.preview.frames.stats
                Thread.sleep(SETTLE_MILLIS)
                fun window(): Triple<Long, Double, Double> {
                    val frames = stats.received.get()
                    val graded = stats.graded.get()
                    val gradeNanos = stats.gradeNanos.get()
                    val cpu = os.processCpuTime
                    val began = System.nanoTime()
                    Thread.sleep(WINDOW_SECONDS * 1000L)
                    val seconds = (System.nanoTime() - began) / 1e9
                    val count = stats.graded.get() - graded
                    val perFrame = if (count == 0L) 0.0 else (stats.gradeNanos.get() - gradeNanos) / 1e6 / count
                    return Triple(stats.received.get() - frames, perFrame, (os.processCpuTime - cpu) / 1e9 / seconds)
                }
                val (plain, _, plainCores) = window()
                camera.preview.look = LOOKS.last()
                Thread.sleep(SETTLE_MILLIS)
                stats.gradeMaxNanos.set(0)
                val (graded, perFrame, gradedCores) = window()
                val fps = graded.toDouble() / WINDOW_SECONDS
                println(
                    "look-cost platform=desktop os=${runtime.platform.os} arch=${System.getProperty("os.arch")} " +
                        "cores=$cores size=${width}x$height fpsWithout=${plain / WINDOW_SECONDS} " +
                        "fpsWith=${"%.1f".format(fps)} gradeMsMean=${"%.2f".format(perFrame)} " +
                        "gradeMsMax=${"%.2f".format(stats.gradeMaxNanos.get() / 1e6)} " +
                        "coresBusyWithout=${"%.2f".format(plainCores)} coresBusyWith=${"%.2f".format(gradedCores)}")
                assertTrue(graded >= plain * 9 / 10, "${width}x$height: $graded frames graded, $plain without")

                // A frame over the whole picture, the most an overlay can cover, and a sticker
                // over the look.
                camera.preview.overlays = listOf(
                    CameraOverlay(solid(640, 360, Color(0x80FFFFFF.toInt())), Rect(0f, 0f, 1f, 1f)),
                    CameraOverlay(solid(256, 128, Color.Magenta), Rect(0.7f, 0.8f, 0.95f, 0.95f), alpha = 0.8f),
                ).map(::PreparedOverlay)
                Thread.sleep(SETTLE_MILLIS)
                stats.gradeMaxNanos.set(0)
                val (overlaid, overlaidPerFrame, overlaidCores) = window()
                println(
                    "overlay-cost platform=desktop os=${runtime.platform.os} arch=${System.getProperty("os.arch")} " +
                        "cores=$cores size=${width}x$height fpsWithout=${plain / WINDOW_SECONDS} " +
                        "fpsWith=${"%.1f".format(overlaid.toDouble() / WINDOW_SECONDS)} " +
                        "drawMsMean=${"%.2f".format(overlaidPerFrame)} " +
                        "drawMsMax=${"%.2f".format(stats.gradeMaxNanos.get() / 1e6)} " +
                        "coresBusyWith=${"%.2f".format(overlaidCores)}")
                assertTrue(overlaid >= plain * 9 / 10, "${width}x$height: $overlaid frames overlaid, $plain without")
            }
        }
    }

    /** A [width] x [height] picture all [color]. */
    private fun solid(width: Int, height: Int, color: Color): ImageBitmap = ImageBitmap(width, height).also {
        Canvas(it).drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { this.color = color })
    }

    /**
     * A stream of a GStreamer test pattern, as BGRA at [width] by [height] and 30 fps, into a
     * preview of its own.
     */
    private inner class PatternStream(width: Int, height: Int, pattern: String) : AutoCloseable {
        /** The preview the stream feeds. */
        val preview = DesktopPreview(mirrored = false)

        /** The running stream. */
        private val stream: CameraStream

        init {
            val record = TestPatternDevices.record(
                DesktopOs.LINUX, 1, TestPatternDevices.rawCaps(width to height, format = "BGRA"))
            val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true $pattern"))
            val formats = DeviceFormats.of(record.caps)
            val choice = assertNotNull(formats.streamCaps(formats.formats.first()))
            val started = GstStreamFactory(runtime, devices)
                .start(record, choice, preview, GstStreamTest.RecordingEvents()) { false }
            stream = assertIs<StreamStart.Streaming>(started, "$started").stream
        }

        /** The bytes of the next frame the preview is offered, as BGRA rows without padding. */
        fun awaitFrame(): ByteArray {
            val seen = preview.frames.stats.received.get()
            while (preview.frames.stats.received.get() < seen + 2) Thread.sleep(5)
            val image = assertNotNull(preview.frames.current()).image
            val bitmap = org.jetbrains.skia.Bitmap()
            bitmap.allocPixels(image.imageInfo)
            check(image.readPixels(bitmap, 0, 0))
            return assertNotNull(bitmap.readPixels()).also { bitmap.close() }
        }

        /** Waits until a frame has been graded. */
        fun awaitGraded() {
            val graded = preview.frames.stats.graded.get()
            while (preview.frames.stats.graded.get() < graded + 2) Thread.sleep(5)
        }

        override fun close() = stream.close()
    }

    private companion object {
        /** How long a change has to settle before it's measured. */
        const val SETTLE_MILLIS = 500L

        /** How long each measurement runs. */
        const val WINDOW_SECONDS = 4

        /** Looks of each kind: a matrix with offsets, a table that bends, both at part strength. */
        val LOOKS = listOf(
            Look(ColorMatrix(floatArrayOf(
                1.1f, 0.05f, 0f, 0f, 12f,
                0f, 1f, 0.05f, 0f, 4f,
                0.05f, 0f, 0.85f, 0f, -10f,
                0f, 0f, 0f, 1f, 0f,
            ))),
            Look(lut = ColorLut.parseCube(FILM_CUBE)),
            Look(ColorMatrix().apply { setToSaturation(0.4f) }, ColorLut.parseCube(FILM_CUBE), intensity = 0.8f),
        )

        /** A 9x9x9 table that bends every channel: lifted shadows, a warm cast, a crush. */
        val FILM_CUBE: String
            get() = buildString {
                append("LUT_3D_SIZE 9\n")
                for (b in 0..8) for (g in 0..8) for (r in 0..8) {
                    fun curve(x: Float) = 0.06f + 0.9f * x * x * (3 - 2 * x)
                    append("${curve(r / 8f) * 1.05f} ${curve(g / 8f)} ${curve(b / 8f) * 0.9f}\n")
                }
            }

        /** [source]'s BGRA rows graded by [look] as the shared table says, padding untouched. */
        fun expected(look: Look, source: ByteArray, stride: Int, width: Int, height: Int): ByteArray {
            val table = LookTable.of(look)!!
            val out = FloatArray(3)
            val expected = source.copyOf()
            for (row in 0 until height) {
                for (x in 0 until width) {
                    val at = row * stride + x * 4
                    table.apply(
                        (source[at + 2].toInt() and 0xFF) / 255f,
                        (source[at + 1].toInt() and 0xFF) / 255f,
                        (source[at].toInt() and 0xFF) / 255f, out)
                    expected[at + 2] = FrameGrade.toLevel(out[0])
                    expected[at + 1] = FrameGrade.toLevel(out[1])
                    expected[at] = FrameGrade.toLevel(out[2])
                }
            }
            return expected
        }
    }
}
