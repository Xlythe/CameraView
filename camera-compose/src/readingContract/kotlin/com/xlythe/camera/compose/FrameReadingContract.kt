package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.ReadingFixtures.ReadingFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What every platform's barcode, text and document detectors find in the same frames: the same
 * values and shapes, with corners where the fixtures put them in frame coordinates, however the
 * camera was held, from YUV and BGRA alike. A test per platform runs these with its own
 * detectors: ZXing and Tesseract on the desktop, Vision in the iOS simulator, ML Kit and
 * camera-view's finder on an Android device.
 *
 * Each test also logs how long the platform's detector took a frame, for the PR's numbers.
 */
abstract class FrameReadingContract {
    /**
     * Whether this machine has Latin text's model. Where it does, the text is read; where it
     * doesn't, recognition is held to failing as a missing model makes it.
     */
    abstract val latinTextAvailable: Boolean

    /**
     * Whether some script's model is missing here, as an app that didn't add it: on the desktop,
     * whose tests have Latin's data alone, and on Android, whose test APK has Latin's model alone.
     */
    abstract val someScriptIsMissing: Boolean

    /** The platform's name, in the timings logged. */
    abstract val platform: String

    /**
     * What a script without its model reports: a model the app can add, except where the OS
     * brings every model it has.
     */
    open val missingScript: Capability<Unit> =
        Capability.Unavailable(UnavailableReason.ModelMissing)

    /** How far a barcode's corner may land from where it is, as a share of the frame. */
    open val barcodeTolerance: Float = 0.02f

    /** How far a line's corner may land from its ink's, as a share of the frame. */
    open val textTolerance: Float = 0.03f

    /** How far a document's corner may land from where it is, as a share of the frame. */
    open val documentTolerance: Float = 0.03f

    /**
     * Whether the platform's scanner reads behind the frames, as a browser's must, whose one
     * thread can't wait for it: a scan returns what an earlier frame held, and the tests scan a
     * frame until what they get is from it.
     */
    open val readsBehind: Boolean = false

    @Test
    fun barcodesAndDocumentsCanBeReadOnEveryPlatform() {
        assertEquals(Capability.Supported(Unit), BarcodeScanner.availability)
        assertEquals(Capability.Supported(Unit), DocumentFinder.availability)
    }

    @Test
    fun barcodesAreFoundWhereTheyAreHoweverTheCameraIsHeld() = reading {
        val scene = ReadingFixtures.barcodes()
        BarcodeScanner().use { scanner ->
            for (turn in TURNS) {
                val frame = ReadingFixtures.frame(scene, turn)
                val found = scanned(scanner, frame)
                assertBarcodes(found, frame, "turned $turn")
            }
            val timed = ReadingFixtures.frame(scene, 90)
            if (readsBehind) {
                val start = TimeSource.Monotonic.markNow()
                scanned(scanner, ReadingFixtures.frame(scene, 90))
                println("reading-timing platform=$platform detector=barcodes msPerFrame=${start.elapsedNow().inWholeMilliseconds}")
            } else {
                time("barcodes") { scanner.scan(timed.frame) }
            }
        }
    }

    @Test
    fun barcodesAreFoundInBgraAndInAMirroredViewfinder() = reading {
        val scene = ReadingFixtures.barcodes()
        BarcodeScanner().use { scanner ->
            val bgra = ReadingFixtures.frame(scene, 270, format = FrameFormat.BGRA_8888)
            assertBarcodes(scanned(scanner, bgra), bgra, "as BGRA")
            // A front camera's viewfinder mirrors its frames; the frames, and so the corners in
            // frame coordinates, aren't.
            val mirrored = ReadingFixtures.frame(scene, 270, mirrored = true)
            assertBarcodes(scanned(scanner, mirrored), mirrored, "mirrored")
        }
    }

    /**
     * Each barcode carries the time of the frame it's found in: the frame scanned, or, where the
     * scanner reads behind the frames, an earlier one, in whose coordinates its corners are, and
     * none before the first frame is read.
     */
    @Test
    fun eachBarcodeSaysTheFrameItIsFoundIn() = reading {
        val scene = ReadingFixtures.barcodes()
        val first = ReadingFixtures.frame(scene, 0)
        val second = ReadingFixtures.frame(scene, 90)
        BarcodeScanner().use { scanner ->
            if (readsBehind) {
                assertEquals(emptyList(), scanner.scan(first.frame), "before the first frame is read")
                scanned(scanner, first)
                val behind = scanner.scan(second.frame)
                assertEquals(setOf(first.frame.timestampNanos), behind.map { it.timestampNanos }.toSet(), "$behind")
                assertBarcodes(behind, first, "the earlier frame's")
            } else {
                val found = scanner.scan(first.frame)
                assertTrue(found.isNotEmpty())
                assertEquals(setOf(first.frame.timestampNanos), found.map { it.timestampNanos }.toSet(), "$found")
            }
        }
    }

    @Test
    fun onlyTheFormatsAskedForAreFound() = reading {
        val frame = ReadingFixtures.frame(ReadingFixtures.barcodes(), 90)
        BarcodeScanner(setOf(BarcodeFormat.QR_CODE)).use { scanner ->
            assertEquals(listOf(BarcodeFormat.QR_CODE), scanned(scanner, frame).map { it.format })
        }
        // UPC-A is an EAN-13 starting with 0, which is how it reads where only EAN-13 is asked.
        BarcodeScanner(setOf(BarcodeFormat.EAN_13)).use { scanner ->
            val found = scanned(scanner, frame)
            assertEquals(1, found.size, "$found")
            assertEquals(BarcodeFormat.EAN_13, found[0].format)
            assertEquals("0036000291452", found[0].value)
        }
    }

    @Test
    fun textIsReadWhereItIsHoweverTheCameraIsHeld() = reading {
        val scene = ReadingFixtures.text()
        TextRecognizer(TextScript.LATIN).use { recognizer ->
            if (!latinTextAvailable) {
                assertEquals(missingScript, TextRecognizer.availability(TextScript.LATIN))
                assertFailsWith<IllegalStateException> {
                    recognizer.recognize(ReadingFixtures.frame(scene, 0).frame)
                }
                return@reading
            }
            assertEquals(Capability.Supported(Unit), TextRecognizer.availability(TextScript.LATIN))
            for (turn in TURNS) {
                val frame = ReadingFixtures.frame(scene, turn)
                assertText(recognized(recognizer, frame), frame, "turned $turn")
            }
            val bgra = ReadingFixtures.frame(scene, 90, format = FrameFormat.BGRA_8888)
            assertText(recognized(recognizer, bgra), bgra, "as BGRA")
            if (readsBehind) {
                val start = TimeSource.Monotonic.markNow()
                recognized(recognizer, ReadingFixtures.frame(scene, 90))
                println("reading-timing platform=$platform detector=text msPerFrame=${start.elapsedNow().inWholeMilliseconds}")
            } else {
                val timed = ReadingFixtures.frame(scene, 90).frame
                time("text") { recognizer.recognize(timed) }
            }
        }
    }

    /**
     * What's read carries the time of the frame it's read in: the frame handed over, or, where
     * the recognizer reads behind the frames, an earlier one, in whose coordinates its lines are,
     * and none, at [Long.MIN_VALUE], before the first frame is read.
     */
    @Test
    fun eachTextSaysTheFrameItIsReadIn() = reading {
        if (!latinTextAvailable) return@reading
        val scene = ReadingFixtures.text()
        val first = ReadingFixtures.frame(scene, 0)
        val second = ReadingFixtures.frame(scene, 90)
        TextRecognizer(TextScript.LATIN).use { recognizer ->
            if (readsBehind) {
                val none = recognizer.recognize(first.frame)
                assertEquals(emptyList(), none.lines, "before the first frame is read")
                assertEquals(Long.MIN_VALUE, none.timestampNanos, "before the first frame is read")
                recognized(recognizer, first)
                val behind = recognizer.recognize(second.frame)
                assertEquals(first.frame.timestampNanos, behind.timestampNanos, "$behind")
                assertText(behind, first, "the earlier frame's")
            } else {
                val read = recognizer.recognize(first.frame)
                assertEquals(first.frame.timestampNanos, read.timestampNanos, "$read")
                assertText(read, first, "the frame's own")
            }
        }
    }

    @Test
    fun aScriptWithoutItsModelIsUnavailableAndFailsToBeRead() {
        val missing = TextScript.entries.filter {
            TextRecognizer.availability(it) !is Capability.Supported
        }
        assertEquals(someScriptIsMissing, missing.isNotEmpty(), "missing: $missing")
        val frame = ReadingFixtures.frame(ReadingFixtures.text(), 0).frame
        for (script in missing) {
            assertEquals(missingScript, TextRecognizer.availability(script), "$script")
            TextRecognizer(script).use { recognizer ->
                assertFailsWith<IllegalStateException>("$script") { recognizer.recognize(frame) }
            }
        }
    }

    @Test
    fun documentsAreFoundAndToldApartByShape() {
        DocumentFinder().use { finder ->
            for ((corners, shape) in listOf(
                ReadingFixtures.PAGE to DocumentShape.PAGE,
                ReadingFixtures.CARD to DocumentShape.CARD,
                ReadingFixtures.RECEIPT to DocumentShape.RECEIPT,
            )) {
                val scene = ReadingFixtures.document(corners)
                for (turn in TURNS) {
                    val frame = ReadingFixtures.frame(scene, turn)
                    val found = assertNotNull(finder.find(frame.frame), "$shape turned $turn")
                    assertEquals(shape, found.shape, "turned $turn: $found")
                    assertCorners(corners, found.corners, frame, documentTolerance, "$shape $turn")
                    assertTrue(found.confidence in 0f..1f, "$found")
                }
            }
            val page = ReadingFixtures.frame(ReadingFixtures.document(ReadingFixtures.PAGE), 90)
            time("documents") { finder.find(page.frame) }
        }
    }

    @Test
    fun nothingIsFoundInAFrameOfNothing() = reading {
        val frame = ReadingFixtures.frame(ReadingFixtures.Scene(128), 90)
        BarcodeScanner().use { scanner ->
            if (readsBehind) {
                // The codes of a frame read before go once the frame of nothing is read.
                scanned(scanner, ReadingFixtures.frame(ReadingFixtures.barcodes(), 90))
                val start = TimeSource.Monotonic.markNow()
                while (scanner.scan(frame.frame).isNotEmpty()) {
                    assertTrue(start.elapsedNow() < READ_TIMEOUT, "the frame of nothing still has codes")
                    withContext(Dispatchers.Default) { delay(1) }
                }
            } else {
                assertEquals(emptyList(), scanner.scan(frame.frame))
            }
        }
        DocumentFinder().use { assertNull(it.find(frame.frame)) }
        if (latinTextAvailable) {
            TextRecognizer().use { assertEquals(emptyList(), recognized(it, frame).lines) }
        }
    }

    @Test
    fun closingWhileReadingEndsTheReadAndThenFindsNothing() = runTest {
        val barcodes = ReadingFixtures.frame(ReadingFixtures.barcodes(), 0)
        val text = ReadingFixtures.frame(ReadingFixtures.text(), 0)
        repeat(3) {
            val scanner = BarcodeScanner()
            val recognizer = TextRecognizer()
            withContext(Dispatchers.Default) {
                val scanning = async { scanner.scan(barcodes.frame) }
                val reading = async {
                    if (latinTextAvailable) recognizer.recognize(text.frame) else null
                }
                // Closed as the reads start, or before, or once they're done: each returns.
                scanner.close()
                recognizer.close()
                scanning.await()
                reading.await()
            }
            assertEquals(emptyList(), scanner.scan(barcodes.frame))
            assertEquals(emptyList(), recognizer.recognize(text.frame).lines)
        }
    }

    /** Runs [test], waiting in real time, as a scanner that reads behind the frames needs. */
    private fun reading(test: suspend () -> Unit): TestResult = runTest(timeout = READ_TIMEOUT * 4) { test() }

    /**
     * What [scanner] finds in [frame] itself: the first scan's where the scanner blocks, and
     * where it reads behind the frames, the first whose codes are from [frame].
     */
    private suspend fun scanned(scanner: BarcodeScanner, frame: ReadingFrame): List<Barcode> {
        val start = TimeSource.Monotonic.markNow()
        var found = scanner.scan(frame.frame)
        while (readsBehind && (found.isEmpty() || found.any { it.timestampNanos != frame.frame.timestampNanos })) {
            assertTrue(start.elapsedNow() < READ_TIMEOUT, "no scan of the frame turned ${frame.frame.rotationDegrees}: $found")
            // Real time, so the scanner gets the page's thread.
            withContext(Dispatchers.Default) { delay(1) }
            found = scanner.scan(frame.frame)
        }
        return found
    }

    /**
     * What [recognizer] reads in [frame] itself: the first reading where the recognizer blocks,
     * and where it reads behind the frames, the first that's of [frame].
     */
    private suspend fun recognized(recognizer: TextRecognizer, frame: ReadingFrame): RecognizedText {
        val start = TimeSource.Monotonic.markNow()
        var read = recognizer.recognize(frame.frame)
        while (readsBehind && read.timestampNanos != frame.frame.timestampNanos) {
            assertTrue(start.elapsedNow() < READ_TIMEOUT, "no reading of the frame turned ${frame.frame.rotationDegrees}: $read")
            // Real time, so the recognizer gets the page's thread.
            withContext(Dispatchers.Default) { delay(1) }
            read = recognizer.recognize(frame.frame)
        }
        return read
    }

    /** Checks [found] holds the barcodes' scene's three codes, where they are in [frame]. */
    private fun assertBarcodes(found: List<Barcode>, frame: ReadingFrame, case: String) {
        val byFormat = found.associateBy { it.format }
        assertEquals(
            setOf(BarcodeFormat.QR_CODE, BarcodeFormat.CODE_128, BarcodeFormat.UPC_A),
            byFormat.keys, "$case: $found")
        val qr = byFormat.getValue(BarcodeFormat.QR_CODE)
        assertEquals("https://github.com/Xlythe/CameraView", qr.value)
        assertCorners(ReadingFixtures.qrCorners, qr.corners, frame, barcodeTolerance, "$case QR")
        val code128 = byFormat.getValue(BarcodeFormat.CODE_128)
        assertEquals("CAMERAVIEW-622", code128.value)
        assertCorners(
            ReadingFixtures.code128Corners, code128.corners, frame, barcodeTolerance,
            "$case Code 128")
        val upcA = byFormat.getValue(BarcodeFormat.UPC_A)
        assertEquals("036000291452", upcA.value)
        assertCorners(
            ReadingFixtures.upcACorners, upcA.corners, frame, barcodeTolerance, "$case UPC-A")
    }

    /** Checks [text] holds the text scene's two lines and their words, where they are. */
    private fun assertText(text: RecognizedText, frame: ReadingFrame, case: String) {
        assertEquals(
            ReadingFixtures.TEXT_LINES.map { it.first }, text.lines.map { it.text },
            "$case: $text")
        for ((index, line) in text.lines.withIndex()) {
            assertCorners(
                ReadingFixtures.lineCorners(index), line.corners, frame, textTolerance,
                "$case line $index")
            assertEquals(line.text.split(' '), line.words.map { it.text }, "$case: $line")
            assertTrue(line.confidence in 0f..1f, "$line")
            for (word in line.words) {
                // Each word lies within its line.
                val bounds = line.bounds
                val wordBounds = word.bounds
                assertTrue(
                    wordBounds.left >= bounds.left - textTolerance &&
                        wordBounds.right <= bounds.right + textTolerance &&
                        wordBounds.top >= bounds.top - textTolerance &&
                        wordBounds.bottom <= bounds.bottom + textTolerance,
                    "$case: $word outside $line")
            }
        }
        assertEquals(TEXT_JOINED, text.text)
    }

    /**
     * Checks [actual], in frame coordinates, is [expected], in the scene's pixels clockwise from
     * the top left, to within [tolerance] of the frame.
     */
    private fun assertCorners(
        expected: List<Offset>,
        actual: List<Offset>,
        frame: ReadingFrame,
        tolerance: Float,
        case: String,
    ) {
        val wanted = expected.map(frame::toFrame)
        assertEquals(4, actual.size, "$case: $actual")
        for (i in 0 until 4) {
            if (abs(wanted[i].x - actual[i].x) > tolerance ||
                abs(wanted[i].y - actual[i].y) > tolerance) {
                fail("$case: corner $i at ${actual[i].shown}, not ${wanted[i].shown}; all " +
                    "${actual.map { it.shown }}, not ${wanted.map { it.shown }}")
            }
        }
    }

    /** A point to three places, as Offset's own text rounds it to one. */
    private val Offset.shown: String
        get() = "(${(x * 1000).roundToInt() / 1000.0}, ${(y * 1000).roundToInt() / 1000.0})"

    /** Logs how long [read] takes a frame, over a few after the first. */
    private fun time(what: String, read: () -> Unit) {
        read()
        val runs = 5
        val start = TimeSource.Monotonic.markNow()
        repeat(runs) { read() }
        val millis = start.elapsedNow().inWholeMicroseconds / runs / 1000.0
        println("reading-timing platform=$platform detector=$what msPerFrame=$millis")
    }

    private companion object {
        /** Each quarter turn a camera's frames come in. */
        val TURNS = listOf(0, 90, 180, 270)

        /** How long a scanner that reads behind the frames may take a frame, loading included. */
        val READ_TIMEOUT = 60.seconds

        /** The text scene's text, as [RecognizedText.text] gives it. */
        val TEXT_JOINED = ReadingFixtures.TEXT_LINES.joinToString("\n") { it.first }
    }
}
