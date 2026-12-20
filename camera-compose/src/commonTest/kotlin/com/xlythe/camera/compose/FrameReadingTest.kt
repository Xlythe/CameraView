package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What every platform's detectors share: the upright brightness they read, how what they find
 * maps back to frame coordinates, how codes and lines are tidied so each platform gives the
 * same, and how a detector is opened, read with and closed from another thread.
 */
class FrameReadingTest {
    @Test
    fun theLumaReadsUprightWhateverTheFramesTurn() {
        val scene = ReadingFixtures.barcodes()
        for (turn in listOf(0, 90, 180, 270)) {
            for (format in FrameFormat.entries) {
                val luma = UprightLuma()
                luma.read(ReadingFixtures.frame(scene, turn, format = format).frame)
                assertEquals(ReadingFixtures.WIDTH, luma.width)
                assertEquals(ReadingFixtures.HEIGHT, luma.height)
                for (i in 0 until ReadingFixtures.WIDTH * ReadingFixtures.HEIGHT step 997) {
                    assertEquals(scene.luma[i], luma.bytes[i], "$turn $format at $i")
                }
            }
        }
    }

    @Test
    fun aMirroredViewfinderLeavesTheLumaAsTheSceneIs() {
        // A front camera's viewfinder mirrors its frames, whose pixels aren't a mirror image.
        val scene = ReadingFixtures.barcodes()
        val luma = UprightLuma()
        luma.read(ReadingFixtures.frame(scene, 270, mirrored = true).frame)
        assertEquals(scene.luma[ReadingFixtures.WIDTH + 70], luma.bytes[ReadingFixtures.WIDTH + 70])
    }

    @Test
    fun pixelsAPlatformTurnedAndMirroredAreReadAsTheSceneAndPlacedInTheSensorsFrame() {
        // As iOS hands over a recording's frames: the sensor's pixels turned upright for
        // portrait, then mirrored, as a front camera's preview showed them.
        val scene = ReadingFixtures.barcodes()
        val sensor = ReadingFixtures.frame(scene, 90).frame
        val width = ReadingFixtures.WIDTH
        val mirrored = ByteArray(scene.luma.size) {
            val x = it % width
            scene.luma[it - x + width - 1 - x]
        }
        val frame = CameraFrame(
            width, ReadingFixtures.HEIGHT, FrameFormat.YUV_420,
            listOf(FramePlane(width, 1, ArrayPlaneData(mirrored))), 0, false, 0L,
            sensorTurn = 90, sensorMirrored = true)
        val luma = UprightLuma()
        luma.read(frame)
        assertEquals(scene.luma.toList(), luma.bytes.copyOf(scene.luma.size).toList())
        // A point of the scene lands where it is in the sensor's frame.
        val point = Offset(0.2f, 0.7f)
        val expected = ReadingFixtures.ReadingFrame(sensor, 90)
            .toFrame(Offset(point.x * width, point.y * ReadingFixtures.HEIGHT))
        assertNear(expected, sceneToFrame(point, frame))
    }

    @Test
    fun scenePointsMapBackThroughEachTurn() {
        val point = Offset(0.25f, 0.1f)
        val expected = mapOf(
            0 to Offset(0.25f, 0.1f),
            90 to Offset(0.1f, 0.75f),
            180 to Offset(0.75f, 0.9f),
            270 to Offset(0.9f, 0.25f),
        )
        for ((turn, inFrame) in expected) {
            val frame = ReadingFixtures.frame(ReadingFixtures.Scene(0), turn).frame
            assertNear(inFrame, sceneToFrame(point, frame))
        }
    }

    @Test
    fun cornersRunClockwiseFromTheTopLeft() {
        val square = listOf(Offset(1f, 1f), Offset(0f, 0f), Offset(0f, 1f), Offset(1f, 0f))
        assertEquals(
            listOf(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 1f), Offset(0f, 1f)),
            clockwiseFromTopLeft(square))
    }

    @Test
    fun upcAReadsTheSameWhicheverWayAPlatformReadsIt() {
        val frame = UprightLuma().apply { read(ReadingFixtures.frame(ReadingFixtures.Scene(0), 0).frame) }
        val corners = listOf(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 1f), Offset(0f, 1f))
        val asEan = FoundBarcode(BarcodeFormat.EAN_13, "0036000291452", corners)
        val asUpc = FoundBarcode(BarcodeFormat.UPC_A, "036000291452", corners)
        val upc = setOf(BarcodeFormat.UPC_A)
        val ean = setOf(BarcodeFormat.EAN_13)
        for (found in listOf(asEan, asUpc)) {
            assertEquals("036000291452", found.asRequested(upc, frame)?.value)
            assertEquals(BarcodeFormat.UPC_A, found.asRequested(upc, frame)?.format)
            assertEquals("0036000291452", found.asRequested(ean, frame)?.value)
            assertEquals(BarcodeFormat.EAN_13, found.asRequested(ean, frame)?.format)
        }
        assertNull(asEan.asRequested(setOf(BarcodeFormat.QR_CODE), frame))
        // A scanner asked for UPC-A also looks for EAN-13, which some platforms read it as.
        assertEquals(setOf(BarcodeFormat.UPC_A, BarcodeFormat.EAN_13), scanned(upc))
        // An EAN-13 that doesn't start with 0 isn't a UPC-A.
        val other = FoundBarcode(BarcodeFormat.EAN_13, "4006381333931", corners)
        assertNull(other.asRequested(upc, frame))
    }

    @Test
    fun aCodeFoundAlongSeveralLinesIsOneCode() {
        fun line(y: Float, value: String = "1") = FoundBarcode(
            BarcodeFormat.CODE_128, value,
            listOf(Offset(0.1f, y), Offset(0.9f, y), Offset(0.9f, y + 0.1f), Offset(0.1f, y + 0.1f)))
        val found = listOf(line(0.2f), line(0.25f), line(0.6f), line(0.22f, "2")).withoutRepeats()
        assertEquals(3, found.size, "${found.map { it.corners }}")
    }

    @Test
    fun aOneDCodesLineIsMeasuredOutToItsBars() {
        // As ZXing and older Vision give a 1D code: the line it read across it.
        val scene = ReadingFixtures.barcodes()
        val frame = ReadingFixtures.frame(scene, 0)
        val luma = UprightLuma()
        luma.read(frame.frame)
        val at = ReadingFixtures.UPC_A_AT
        val y = (at.y + 50f) / ReadingFixtures.HEIGHT
        val start = Offset((at.x + 20f) / ReadingFixtures.WIDTH, y)
        val end = Offset((at.x + 360f) / ReadingFixtures.WIDTH, y)
        val line = FoundBarcode(BarcodeFormat.UPC_A, "036000291452", listOf(start, end, end, start))
        val measured = BarcodeBars.measured(line, luma)
        val expected = ReadingFixtures.upcACorners.map(frame::toFrame)
        val actual = clockwiseFromTopLeft(measured.corners)
        for (i in 0 until 4) assertNear(expected[i], actual[i], 0.005f)
        // A 2D code's corners are its scanner's own.
        val qr = FoundBarcode(BarcodeFormat.QR_CODE, "x", listOf(start, end, end, start))
        assertEquals(qr.corners, BarcodeBars.measured(qr, luma).corners)
    }

    @Test
    fun aLooseSlantedBoxIsMeasuredToTheBars() {
        // As ML Kit gave Code 128 in the fixture: 30 px taller than its bars, and at a slant.
        val scene = ReadingFixtures.barcodes()
        val frame = ReadingFixtures.frame(scene, 0)
        val luma = UprightLuma()
        luma.read(frame.frame)
        val box = listOf(
            Offset(346f, 334f), Offset(352f, 124f), Offset(926f, 117f), Offset(926f, 320f),
        ).map { Offset(it.x / ReadingFixtures.WIDTH, it.y / ReadingFixtures.HEIGHT) }
        val found = FoundBarcode(BarcodeFormat.CODE_128, "CAMERAVIEW-622", box)
        val measured = clockwiseFromTopLeft(BarcodeBars.measured(found, luma).corners)
        val expected = ReadingFixtures.code128Corners.map(frame::toFrame)
        for (i in 0 until 4) assertNear(expected[i], measured[i], 0.005f)
    }

    @Test
    fun linesAreTidiedAndTheirConfidenceKeptInRange() {
        val frame = UprightLuma().apply { read(ReadingFixtures.frame(ReadingFixtures.Scene(0), 0).frame) }
        val corners = listOf(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 1f), Offset(0f, 1f))
        val line = FoundLine(
            "  SCANS \t TEXT  ", corners, 1.2f,
            listOf(FoundWord(" SCANS", corners, -1f), FoundWord(" ", corners, 0.5f)))
        val tidied = assertNotNull(line.inFrame(frame))
        assertEquals("SCANS TEXT", tidied.text)
        assertEquals(1f, tidied.confidence)
        assertEquals(listOf("SCANS"), tidied.words.map { it.text })
        assertEquals(0f, tidied.words[0].confidence)
        assertNull(FoundLine("  ", corners, 1f, emptyList()).inFrame(frame))
    }

    @Test
    fun documentsAreToldApartByTheirSides() {
        for ((corners, shape) in listOf(
            ReadingFixtures.PAGE to DocumentShape.PAGE,
            ReadingFixtures.CARD to DocumentShape.CARD,
            ReadingFixtures.RECEIPT to DocumentShape.RECEIPT,
        )) {
            assertEquals(shape, shapeOf(aspect(corners, 1f, 1f)))
        }
    }

    @Test
    fun theCommonPageFinderFindsEachDocument() {
        val finder = PageFinder()
        for (corners in listOf(ReadingFixtures.PAGE, ReadingFixtures.CARD, ReadingFixtures.RECEIPT)) {
            val luma = UprightLuma()
            luma.read(ReadingFixtures.frame(ReadingFixtures.document(corners), 0).frame)
            val found = assertNotNull(finder.find(luma), "$corners")
            val actual = clockwiseFromTopLeft(found.corners)
            for (i in 0 until 4) {
                val expected = Offset(
                    corners[i].x / ReadingFixtures.WIDTH, corners[i].y / ReadingFixtures.HEIGHT)
                assertNear(expected, actual[i], 0.02f)
            }
            assertTrue(found.confidence in 0.5f..1f, "${found.confidence}")
        }
        val blank = UprightLuma()
        blank.read(ReadingFixtures.frame(ReadingFixtures.Scene(128), 0).frame)
        assertNull(finder.find(blank))
    }

    @Test
    fun aDetectorIsOpenedOnceOnTheFirstRead() {
        var opened = 0
        val gate = EngineGate { opened++; FakeEngine() }
        assertEquals(0, opened)
        assertEquals("read", gate.read("closed", { "missing" }) { "read" })
        assertEquals("read", gate.read("closed", { "missing" }) { "read" })
        assertEquals(1, opened)
    }

    @Test
    fun aPlatformWithoutTheDetectorIsAskedOnce() {
        var opened = 0
        val gate = EngineGate<FakeEngine> { opened++; null }
        assertEquals("missing", gate.read("closed", { "missing" }) { "read" })
        assertEquals("missing", gate.read("closed", { "missing" }) { "read" })
        assertEquals(1, opened)
    }

    @Test
    fun closingWhileReadingCancelsTheReadAndClosesAfterIt() {
        val engine = FakeEngine()
        val gate = EngineGate { engine }
        val result = gate.read("closed", { "missing" }) {
            gate.close()
            assertTrue(it.cancelled)
            assertTrue(!it.closed, "closed under the read")
            // Another read meanwhile finds nothing rather than failing.
            assertEquals("closed", gate.read("closed", { "missing" }) { "read" })
            "read"
        }
        assertEquals("read", result)
        assertTrue(engine.closed)
        assertEquals("closed", gate.read("closed", { "missing" }) { "read" })
    }

    @Test
    fun aSecondReadAtOnceIsRefused() {
        val gate = EngineGate { FakeEngine() }
        gate.read(Unit, {}) {
            assertFailsWith<IllegalStateException> { gate.read(Unit, {}) {} }
        }
    }

    @Test
    fun closingWhenIdleClosesAtOnceAndOnlyOnce() {
        val engine = FakeEngine()
        val gate = EngineGate { engine }
        gate.read(Unit, {}) {}
        gate.close()
        gate.close()
        assertEquals(1, engine.closes)
        assertEquals("closed", gate.read("closed", { "missing" }) { "read" })
    }

    /** A detector that remembers what was asked of it. */
    private class FakeEngine : FrameEngine {
        /** Whether a read was asked to end early. */
        var cancelled = false

        /** How many times it was closed. */
        var closes = 0

        /** Whether it was closed. */
        val closed: Boolean
            get() = closes > 0

        override fun cancel() {
            cancelled = true
        }

        override fun close() {
            closes++
        }
    }

    /** Checks [actual] is within [tolerance] of [expected] on both axes. */
    private fun assertNear(expected: Offset, actual: Offset, tolerance: Float = 1e-4f) {
        assertTrue(
            abs(expected.x - actual.x) <= tolerance && abs(expected.y - actual.y) <= tolerance,
            "(${actual.x * ReadingFixtures.WIDTH}, ${actual.y * ReadingFixtures.HEIGHT}) px, not " +
                "(${expected.x * ReadingFixtures.WIDTH}, ${expected.y * ReadingFixtures.HEIGHT})")
    }
}
