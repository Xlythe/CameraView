@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVCaptureSession
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSetAttachment
import platform.CoreMedia.kCMAttachmentMode_ShouldPropagate
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.CFBridgingRetain
import platform.ImageIO.kCGImagePropertyExifDictionary
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A recording and frame analysis share the session's one video data output, so either starts
 * while the other runs, as Android's and the desktop's do: a session that takes one output at a
 * time takes it once.
 */
class SharedVideoOutputTest {
    /** The session's output, which refuses a second add. */
    private val output = FakeVideoDataOutput()

    /** Where the analyzer runs, by hand. */
    private val analysisQueue = ManualQueue()

    /** The output under test. */
    private val shared = SharedVideoOutput(output, analysisQueue)

    /** What the analyzer was handed: each frame's timestamp and how it was turned. */
    private val analyzed = mutableListOf<Pair<Long, CaptureOrientation?>>()

    /** What the analyzer was told of each frame's capture. */
    private val details = mutableListOf<FrameDetails>()

    /** Takes frames for analysis. */
    private val analyzer = FrameListener { _, timestampNanos, turnedTo, captured ->
        analyzed += timestampNanos to turnedTo
        details += captured
    }

    /** The timestamps the recording was handed. */
    private val recorded = mutableListOf<Long>()

    /** Frames made and not yet released. */
    private val made = mutableListOf<SampleBuffer>()

    @AfterTest
    fun releaseTheFrames() {
        made.forEach { it.close() }
    }

    @Test
    fun aRecordingStartedDuringAnalysisSharesItsOutput() {
        assertTrue(shared.start(BGRA, analyzer))
        assertTrue(shared.startRecording { recorded += it.ptsNanos })
        assertEquals(listOf<UInt?>(BGRA), output.adds, "one output, in the analyzer's format")
        assertEquals(0, output.refusals)

        frame(1)
        val portrait = CaptureOrientation(1, mirrored = true)
        shared.lock(portrait)
        frame(2)
        assertEquals(listOf(1L, 2L), recorded)
        assertEquals(listOf(1L to null, 2L to portrait), analyzed, "the same frames, as turned")
        assertEquals(listOf<CaptureOrientation?>(portrait), output.turns)

        shared.stopRecording()
        assertEquals(listOf(portrait, null), output.turns, "the sensor's frames again")
        assertTrue(output.isAdded, "analysis goes on")
        frame(3)
        assertEquals(3L to null, analyzed.last())
        assertEquals(listOf(1L, 2L), recorded)

        shared.stop()
        assertFalse(output.isAdded)
        assertEquals(1, output.removes)
    }

    @Test
    fun analysisStartedDuringARecordingSharesItsOutputInItsFormat() {
        assertTrue(shared.startRecording { recorded += it.ptsNanos })
        assertTrue(shared.start(BGRA, analyzer))
        // The writer keeps one format for the whole file, so the analyzer's frames convert.
        assertEquals(listOf<UInt?>(null), output.adds)
        assertEquals(0, output.refusals)

        frame(1)
        frame(2)
        assertEquals(listOf(1L, 2L), recorded)
        assertEquals(listOf(1L, 2L), analyzed.map { it.first })

        shared.stop()
        assertTrue(output.isAdded, "the recording goes on")
        frame(3)
        assertEquals(listOf(1L, 2L, 3L), recorded)
        assertEquals(2, analyzed.size)

        shared.stopRecording()
        assertFalse(output.isAdded)
        assertEquals(listOf<UInt?>(null), output.adds)
    }

    @Test
    fun aSlowAnalyzerNeverHoldsUpTheRecording() {
        shared.start(BGRA, analyzer)
        shared.startRecording { recorded += it.ptsNanos }
        // The analyzer hasn't finished its first frame while four more come.
        for (pts in 1L..5L) push(pts)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), recorded)
        analysisQueue.runAll()
        assertEquals(listOf(1L), analyzed.map { it.first }, "the frames in between are dropped")

        frame(6)
        assertEquals(listOf(1L, 6L), analyzed.map { it.first })
    }

    @Test
    fun eachFrameSaysItsExposureAndItsPlaceAmongTheCamerasFrames() {
        shared.start(BGRA, analyzer)
        frame(1, exposureSeconds = 1.0 / 120, iso = 640)
        // The analyzer is busy with the second while two more come, and AVFoundation drops one.
        push(2)
        push(3)
        output.drop()
        push(4)
        analysisQueue.runAll()
        frame(5)
        assertEquals(listOf(1L, 2L, 5L), analyzed.map { it.first })
        assertEquals(listOf(0L, 1L, 5L), details.map { it.sequence }, "3, 4 and the dropped one")
        assertEquals(8_333_333L, details[0].exposureTimeNanos)
        assertEquals(640, details[0].iso)
        assertNull(details[0].focusDistanceDiopters, "iOS gives its lens position in no unit")
        assertNull(details[1].exposureTimeNanos, "a frame without Exif says nothing")
        assertNull(details[1].iso)
    }

    @Test
    fun anAnalyzerThatStoppedGetsNoFrameItWasntYetHanded() {
        shared.start(BGRA, analyzer)
        shared.startRecording { recorded += it.ptsNanos }
        push(1)
        shared.stop()
        analysisQueue.runAll()
        assertEquals(emptyList(), analyzed)
        assertEquals(listOf(1L), recorded)
    }

    @Test
    fun aSessionWithNoRoomRefusesBoth() {
        output.refuses = true
        assertFalse(shared.start(BGRA, analyzer))
        assertFalse(shared.startRecording { recorded += it.ptsNanos })
        assertEquals(emptyList(), output.adds)
        shared.stop()
        shared.stopRecording()
        assertEquals(0, output.removes)
    }

    @Test
    fun theCameraClosingTakesTheOutputOutWhateverUsesIt() {
        shared.start(BGRA, analyzer)
        shared.startRecording { recorded += it.ptsNanos }
        shared.close()
        assertFalse(output.isAdded)
        push(1)
        analysisQueue.runAll()
        assertEquals(emptyList(), recorded)
        assertEquals(emptyList(), analyzed)

        // A recording's own stop after the close does nothing more.
        shared.stopRecording()
        assertEquals(1, output.removes)
    }

    /**
     * AVFoundation's own output on a session: the simulator has no camera, but its session still
     * says what it holds. A recording's outputs and analysis add one video data output between
     * them, whichever starts first.
     */
    @Test
    fun anAvFoundationSessionHoldsOneVideoOutputForBoth() {
        for (analysisFirst in listOf(true, false)) {
            val session = AVCaptureSession()
            val video = SharedVideoOutput(AvfVideoDataOutput(session), analysisQueue)
            val recording: AvfRecordingOutputs
            if (analysisFirst) {
                assertTrue(video.start(BGRA, analyzer))
                recording = AvfRecordingOutputs(session, withMicrophone = false, video)
            } else {
                recording = AvfRecordingOutputs(session, withMicrophone = false, video)
                assertTrue(video.start(BGRA, analyzer))
            }
            assertTrue(recording.isAdded, "analysis first: $analysisFirst")
            assertEquals(1, session.outputs.size, "analysis first: $analysisFirst")
            recording.close()
            assertEquals(1, session.outputs.size, "analysis goes on")
            video.stop()
            assertEquals(0, session.outputs.size)
        }
    }

    /**
     * Pushes a frame stamped [pts] and lets the analyzer run; with an [exposureSeconds] and an
     * [iso], the frame carries the Exif AVFoundation attaches to a camera's.
     */
    private fun frame(pts: Long, exposureSeconds: Double? = null, iso: Int? = null) {
        val sample = sample(pts)
        if (exposureSeconds != null && iso != null) {
            val exif = CFBridgingRetain(
                mapOf("ExposureTime" to exposureSeconds, "ISOSpeedRatings" to listOf(iso)))
            CMSetAttachment(
                sample, kCGImagePropertyExifDictionary, exif, kCMAttachmentMode_ShouldPropagate)
            CFRelease(exif)
        }
        output.push(sample)
        analysisQueue.runAll()
    }

    /** Pushes a frame stamped [pts], without running the analyzer. */
    private fun push(pts: Long) {
        output.push(sample(pts))
    }

    /** A small frame stamped [pts], released after the test. */
    private fun sample(pts: Long): CMSampleBufferRef =
        SampleBuffer.adopt(syntheticVideoBuffer(4, 4, 0xFF808080.toInt(), pts, 1)).also { made += it }.ref

    private companion object {
        /** Core Video's BGRA. */
        val BGRA: UInt = kCVPixelFormatType_32BGRA
    }
}

/**
 * Where a recording has turned and mirrored the frames as its preview showed them, the analyzer
 * is told only what's left to show them as the preview does now. Checked against frames turned
 * and mirrored for real, a pixel at a time.
 */
class TurnedFrameTurnTest {
    @Test
    fun aTurnedFrameIsToldWhatsLeftToShowItAsThePreviewDoes() {
        val orientations = listOf(1L, 2L, 3L, 4L)
        for (front in listOf(false, true)) {
            for (now in orientations) {
                // The preview: the sensor's frame turned for the interface, mirrored for the front.
                val preview = sensor.turned(iosFrameTurn(now, front)).mirroredIf(front)
                for (then in orientations) {
                    for (mirrored in listOf(false, true)) {
                        // What AVFoundation hands over: turned upright for then, then mirrored.
                        val frame = sensor.turned(iosFrameTurn(then, front)).mirroredIf(mirrored)
                        val (turn, mirror) =
                            iosTurnedFrameTurn(now, CaptureOrientation(then, mirrored), front)
                        assertEquals(
                            preview, frame.turned(turn).mirroredIf(mirror),
                            "front $front, now $now, turned to $then, mirrored $mirrored")
                    }
                }
            }
        }
    }

    /** A grid of distinct pixels, as rows. */
    private class Grid(
        /** The pixels' values, row by row. */
        val rows: List<List<Int>>,
    ) {
        /** Turned clockwise by [degrees], a multiple of 90. */
        fun turned(degrees: Int): Grid {
            var grid = this
            repeat(degrees.mod(360) / 90) { grid = grid.quarterTurned() }
            return grid
        }

        /** Mirrored left to right where [mirrored] says. */
        fun mirroredIf(mirrored: Boolean): Grid =
            if (mirrored) Grid(rows.map { it.reversed() }) else this

        /** Turned clockwise by 90 degrees. */
        private fun quarterTurned(): Grid {
            val height = rows.size
            val width = rows[0].size
            return Grid(List(width) { y -> List(height) { x -> rows[height - 1 - x][y] } })
        }

        override fun equals(other: Any?): Boolean = other is Grid && other.rows == rows

        override fun hashCode(): Int = rows.hashCode()

        override fun toString(): String = rows.toString()
    }

    private companion object {
        /** A 3 x 2 frame as the sensor reads it, every pixel different. */
        val sensor = Grid(listOf(listOf(1, 2, 3), listOf(4, 5, 6)))
    }
}
