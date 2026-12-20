package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.PhotoModeProcessor
import com.xlythe.camera.compose.photo.swapsSides
import com.xlythe.camera.compose.photo.toStored
import com.xlythe.camera.compose.photo.toUpright
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** A decoded picture: [width] by [height] ARGB pixels, row by row. */
internal class Picture(
    /** Columns. */
    val width: Int,
    /** Rows. */
    val height: Int,
    /** The pixels. */
    val argb: IntArray,
)

/**
 * Where the fixtures' faces and hands are, upright fractions of each picture, as people marked
 * them and every platform's detectors agree to within a few pixels.
 */
internal object PortraitFixturePlaces {
    /** Where the crew's noses are, left to right. */
    val CREW_NOSES = listOf(Offset(0.19f, 0.286f), Offset(0.503f, 0.282f), Offset(0.825f, 0.275f))

    /** Where the nose of the person in glasses is. */
    val GLASSES_NOSE = Offset(0.525f, 0.433f)

    /** Where the nose of the person waving is. */
    val WAVE_NOSE = Offset(0.569f, 0.454f)

    /** Where the waving hand's wrist is. */
    val WAVE_WRIST = Offset(0.275f, 0.388f)

    /** Where the waving hand's middle fingertip is. */
    val WAVE_MIDDLE_TIP = Offset(0.24f, 0.085f)
}

/**
 * What every platform's face, hand and person detectors do with the same pictures, handed over
 * as camera frames in each layout and each turn a camera gives them: a test per platform runs
 * these with its own detectors. Where a detector can't run on a platform, the platform's test
 * says so, and the contract holds the detector to saying so too.
 *
 * Positions are checked in frame coordinates, the API's, against where each picture's faces and
 * hands are, which the contract turns as the frame is.
 */
abstract class PortraitContract {
    /** [jpeg], decoded by the platform. */
    internal abstract fun decode(jpeg: ByteArray): Picture

    /** What [FaceDetector.availability] says on this platform. */
    internal abstract val faceAvailability: Capability<Unit>

    /** What [HandDetector.availability] says on this platform. */
    internal abstract val handAvailability: Capability<Unit>

    /** What [PersonSegmenter.availability] says on this platform. */
    internal abstract val matteAvailability: Capability<Unit>

    /** Writes a line the platform's test run keeps, such as a detector's time. */
    internal open fun log(line: String) = println("PortraitContract: $line")

    /**
     * Runs [block] to its end, as runBlocking does where the platform has it: the browser's one
     * thread can't block, so its test returns a promise of the end instead.
     */
    internal abstract fun blocking(block: suspend CoroutineScope.() -> Unit): TestResult

    /** Each detector says what it can do here. */
    @Test
    fun eachDetectorSaysWhetherItCanRun() {
        assertEquals(faceAvailability, FaceDetector.availability)
        assertEquals(handAvailability, HandDetector.availability)
        assertEquals(matteAvailability, PersonSegmenter.availability)
    }

    /** A detector that can't run here says why, and fails a read rather than finding nothing. */
    @Test
    fun aDetectorThatCantRunFailsItsReads() {
        val frame = frames(decode(PortraitFixtureImages.GLASSES)).first()
        if (faceAvailability !is Capability.Supported) {
            assertUnavailable(faceAvailability)
            FaceDetector().use { assertFailsWith<IllegalStateException> { it.detect(frame()) } }
        }
        if (handAvailability !is Capability.Supported) {
            assertUnavailable(handAvailability)
            HandDetector().use { assertFailsWith<IllegalStateException> { it.detect(frame()) } }
        }
        if (matteAvailability !is Capability.Supported) {
            assertUnavailable(matteAvailability)
            PersonSegmenter().use {
                assertFailsWith<IllegalStateException> { it.segment(frame()) }
            }
        }
    }

    /** Three faces side by side are each found, with their landmarks, however the frame turns. */
    @Test
    fun eachFaceOfACrewIsFound() = whereFaces {
        val picture = decode(PortraitFixtureImages.CREW)
        FaceDetector().use { detector ->
            for (frame in frames(picture)) {
                val found = timed("crew faces", frame, { it.timestampNanos }) { detector.detect(frame()) }
                assertFacesAt(found, frame, PortraitFixturePlaces.CREW_NOSES)
            }
        }
    }

    /** A face behind glasses is found, its landmarks the person's own sides. */
    @Test
    fun aFaceBehindGlassesIsFound() = whereFaces {
        val picture = decode(PortraitFixtureImages.GLASSES)
        FaceDetector().use { detector ->
            for (frame in frames(picture)) {
                val found = timed("glasses face", frame, { it.timestampNanos }) { detector.detect(frame()) }
                assertFacesAt(found, frame, listOf(PortraitFixturePlaces.GLASSES_NOSE))
            }
        }
    }

    /** A waving hand is found with its joints, fingers up from the wrist, as the right hand. */
    @Test
    fun aWavingHandIsFound() = whereHands {
        val picture = decode(PortraitFixtureImages.WAVE)
        val expected = PortraitFixturePlaces.WAVE_WRIST
        HandDetector().use { detector ->
            for (frame in frames(picture)) {
                val found = timed("wave hand", frame, { it.timestampNanos }) { detector.detect(frame()) }
                val hand = found.hands.minByOrNull {
                    distance(frame.upright(it.joints.getValue(HandJoint.WRIST)), expected)
                }
                assertNotNull(hand, "no hand in $frame")
                assertEquals(HandJoint.entries.toSet(), hand.joints.keys)
                val wrist = frame.upright(hand.joints.getValue(HandJoint.WRIST))
                val tip = frame.upright(hand.joints.getValue(HandJoint.MIDDLE_TIP))
                assertTrue(distance(wrist, expected) < 0.08f, "the wrist at $wrist in $frame")
                assertTrue(wrist.y - tip.y > 0.15f, "fingers up: tip $tip, wrist $wrist")
                hand.side?.let { assertEquals(HandSide.RIGHT, it, "the side in $frame") }
                log("wave hand ${frame.name}: side ${hand.side}, wrist $wrist, tip $tip")
            }
        }
    }

    /** The matte follows a person's outline against a busy background. */
    @Test
    fun theMatteFollowsAPersonsEdge() = whereMattes {
        val picture = decode(PortraitFixtureImages.EDGE)
        val truth = edgeTruth()
        PersonSegmenter().use { segmenter ->
            for (frame in frames(picture)) {
                val matte = timed("edge matte", frame, { it.timestampNanos }) { segmenter.segment(frame()) }
                assertEquals(frame.timestamp, matte.timestampNanos)
                var both = 0
                var either = 0
                for (row in 0 until TRUTH_ROWS) {
                    for (column in 0 until TRUTH_COLUMNS) {
                        // Cells within two of the outline are where segmenters differ by design.
                        if (nearEdge(truth, column, row)) continue
                        val centre = Offset(
                            (column + 0.5f) / TRUTH_COLUMNS, (row + 0.5f) / TRUTH_ROWS)
                        val person = matte.confidenceAt(frame.toFrame(centre)) >= 0.5f
                        val really = truth[row * TRUTH_COLUMNS + column]
                        if (person && really) both++
                        if (person || really) either++
                    }
                }
                val overlap = both.toFloat() / either
                log("edge matte ${frame.name}: ${matte.width}x${matte.height}, " +
                    "IoU ${(overlap * 1000).roundToInt() / 1000f}")
                assertTrue(overlap >= MIN_MATTE_OVERLAP, "IoU $overlap in $frame")
            }
        }
    }

    /** A frame with no one in it has no faces, no hands, and next to no person in its matte. */
    @Test
    fun aBlankFrameHasNoOne() = blocking {
        val grey = Picture(320, 240, IntArray(320 * 240) { 0xFF808080.toInt() })
        val frame = frames(grey).first()
        if (faceAvailability is Capability.Supported) {
            FaceDetector().use { detector ->
                val found = timed("blank faces", frame, { it.timestampNanos }) { detector.detect(frame()) }
                assertEquals(emptyList(), found.faces)
            }
        }
        if (handAvailability is Capability.Supported) {
            HandDetector().use { detector ->
                val found = timed("blank hands", frame, { it.timestampNanos }) { detector.detect(frame()) }
                assertEquals(emptyList(), found.hands)
            }
        }
        if (matteAvailability is Capability.Supported) {
            PersonSegmenter().use { segmenter ->
                val matte = timed("blank matte", frame, { it.timestampNanos }) { segmenter.segment(frame()) }
                var people = 0
                for (row in 0 until matte.height) {
                    for (column in 0 until matte.width) if (matte[column, row] >= 0.5f) people++
                }
                val share = people.toFloat() / (matte.width * matte.height)
                log("blank matte: ${matte.width}x${matte.height}, $share a person")
                assertTrue(share < 0.1f, "$share of a blank frame a person")
            }
        }
    }

    /** Once closed, a detector finds nothing, without failing. */
    @Test
    fun aClosedDetectorFindsNothing() {
        val frame = frames(decode(PortraitFixtureImages.WAVE)).first()
        val faces = FaceDetector().also { it.close() }
        assertEquals(emptyList(), faces.detect(frame()).faces)
        val hands = HandDetector().also { it.close() }
        assertEquals(emptyList(), hands.detect(frame()).hands)
        val segmenter = PersonSegmenter().also { it.close() }
        assertEquals(0, segmenter.segment(frame()).width)
    }

    /**
     * Closing a detector while it reads, as an app does as its screen goes, ends the read without
     * failing, and every read after it finds nothing.
     */
    @Test
    fun closingWhileReadingEndsTheRead() = whereFaces {
        val frame = frames(decode(PortraitFixtureImages.CREW)).first()
        val detector = FaceDetector()
        val reading = async(Dispatchers.Default) {
            var reads = 0
            // Reads until a read of the frame itself finds nothing, as a closed detector's does.
            while (true) {
                val found = detector.detect(frame())
                if (found.timestampNanos == frame.timestamp) {
                    if (found.faces.isEmpty()) break
                    reads++
                }
                yield()
            }
            reads
        }
        // Lets the detector load and read at least once before it's closed.
        withContext(Dispatchers.Default) { delay(CLOSE_AFTER_MILLIS) }
        detector.close()
        val reads = reading.await()
        log("close while reading: $reads reads before")
        assertEquals(emptyList(), detector.detect(frame()).faces)
    }

    /**
     * A platform that processes its own photo modes offers face retouch where its face detector
     * runs and background blur where its person matte does, and says why where they don't.
     */
    @Test
    fun retouchAndBlurAreOfferedWhereTheirDetectorsRun() {
        val supported = Capability.Supported(Unit)
        val modes = processedPhotoModes(supported, supported)
        assertEquals(faceAvailability, modes[PhotoMode.FACE_RETOUCH])
        assertEquals(matteAvailability, modes[PhotoMode.BACKGROUND_BLUR])
        assertEquals(faceAvailability is Capability.Supported, platformPictureFaces() != null)
        assertEquals(matteAvailability is Capability.Supported, platformPictureSubjects() != null)
    }

    /**
     * Face retouch smooths each face of a crew and leaves the rest of the picture as it was,
     * however the picture is stored.
     */
    @Test
    fun faceRetouchSmoothsEachFaceOfACrew() = whereFaces {
        val upright = decode(PortraitFixtureImages.CREW)
        val noses = PortraitFixturePlaces.CREW_NOSES
        for (orientation in STORED_AS) {
            val before = stored(upright, orientation)
            val after = ArgbPicture(before.width, before.height, before.pixels.copyOf())
            val processor = PhotoModeProcessor(platformPictureFaces(), null)
            val start = TimeSource.Monotonic.markNow()
            val changed = processor.process(after, PhotoMode.FACE_RETOUCH, orientation)
            val millis = start.elapsedNow().inWholeMilliseconds
            assertTrue(changed, "no face retouched, $orientation")
            val original = uprightOf(before, orientation)
            val retouched = uprightOf(after, orientation)
            val near = IntArray(noses.size)
            var away = 0
            for (y in 0 until upright.height) {
                for (x in 0 until upright.width) {
                    val at = y * upright.width + x
                    if (channelDifference(original[at], retouched[at]) <= RETOUCHED) continue
                    val point = Offset((x + 0.5f) / upright.width, (y + 0.5f) / upright.height)
                    val nose = noses.indices.minBy { distance(noses[it], point) }
                    if (distance(noses[nose], point) < FACE_REACH) near[nose]++ else away++
                }
            }
            log("crew retouch $orientation: $millis ms, ${near.toList()} near each nose, " +
                "$away away")
            assertTrue(
                near.all { it >= MIN_RETOUCHED }, "faces retouched ${near.toList()}, $orientation")
            assertEquals(0, away, "pixels retouched away from the faces, $orientation")
        }
    }

    /**
     * Background blur softens what's behind a person and leaves the person as sharp as taken,
     * however the picture is stored.
     */
    @Test
    fun backgroundBlurLeavesThePersonSharp() = whereMattes {
        val upright = decode(PortraitFixtureImages.EDGE)
        val truth = edgeTruth()
        for (orientation in STORED_AS) {
            val before = stored(upright, orientation)
            val after = ArgbPicture(before.width, before.height, before.pixels.copyOf())
            val processor = PhotoModeProcessor(null, platformPictureSubjects())
            val start = TimeSource.Monotonic.markNow()
            val changed = processor.process(after, PhotoMode.BACKGROUND_BLUR, orientation)
            val millis = start.elapsedNow().inWholeMilliseconds
            assertTrue(changed, "no background blurred, $orientation")
            val original = uprightOf(before, orientation)
            val blurred = uprightOf(after, orientation)
            // How much each pixel differs from the next across and down, summed on either side.
            val person = FloatArray(2)
            val behind = FloatArray(2)
            for (y in 0 until upright.height - 1) {
                for (x in 0 until upright.width - 1) {
                    val column = x * TRUTH_COLUMNS / upright.width
                    val row = y * TRUTH_ROWS / upright.height
                    if (nearEdge(truth, column, row)) continue
                    val sums = if (truth[row * TRUTH_COLUMNS + column]) person else behind
                    sums[0] += edgeAt(original, upright.width, x, y)
                    sums[1] += edgeAt(blurred, upright.width, x, y)
                }
            }
            val personKept = person[1] / person[0]
            val behindKept = behind[1] / behind[0]
            log("edge blur $orientation: $millis ms, the person keeps ${percent(personKept)} " +
                "of their edges, the background ${percent(behindKept)}")
            assertTrue(
                personKept >= MIN_PERSON_EDGES, "person's edges $personKept, $orientation")
            assertTrue(
                behindKept <= MAX_BACKGROUND_EDGES, "background's edges $behindKept, $orientation")
        }
    }

    /** [upright] as a camera stores it where [orientation] turns it to be shown. */
    private fun stored(upright: Picture, orientation: MediaOrientation): ArgbPicture {
        val width = if (orientation.swapsSides) upright.height else upright.width
        val height = if (orientation.swapsSides) upright.width else upright.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val shown = orientation.toUpright((x + 0.5f) / width, (y + 0.5f) / height)
                val ux = (shown.x * upright.width).toInt().coerceIn(0, upright.width - 1)
                val uy = (shown.y * upright.height).toInt().coerceIn(0, upright.height - 1)
                pixels[y * width + x] = upright.argb[uy * upright.width + ux]
            }
        }
        return ArgbPicture(width, height, pixels)
    }

    /** [stored]'s pixels, turned by [orientation] to be upright again. */
    private fun uprightOf(stored: ArgbPicture, orientation: MediaOrientation): IntArray {
        val width = if (orientation.swapsSides) stored.height else stored.width
        val height = if (orientation.swapsSides) stored.width else stored.height
        return IntArray(width * height) { at ->
            val point = orientation.toStored(
                (at % width + 0.5f) / width, (at / width + 0.5f) / height)
            val sx = (point.x * stored.width).toInt().coerceIn(0, stored.width - 1)
            val sy = (point.y * stored.height).toInt().coerceIn(0, stored.height - 1)
            stored.pixels[sy * stored.width + sx]
        }
    }

    /** Runs [test] where faces can be found here, as the platform's test says. */
    private fun whereFaces(test: suspend CoroutineScope.() -> Unit): TestResult = blocking {
        if (faceAvailability is Capability.Supported) test() else log("faces can't run here")
    }

    /** Runs [test] where hands can be found here, as the platform's test says. */
    private fun whereHands(test: suspend CoroutineScope.() -> Unit): TestResult = blocking {
        if (handAvailability is Capability.Supported) test() else log("hands can't run here")
    }

    /** Runs [test] where mattes can be made here, as the platform's test says. */
    private fun whereMattes(test: suspend CoroutineScope.() -> Unit): TestResult = blocking {
        if (matteAvailability is Capability.Supported) test() else log("mattes can't run here")
    }

    /**
     * [read]'s result for [frame] itself, its time logged: the first read's where the platform
     * blocks, and where a browser reads behind the frames, the first whose time, as [timeOf]
     * gives it, is [frame]'s.
     */
    private suspend fun <R> timed(what: String, frame: FixtureFrame, timeOf: (R) -> Long, read: () -> R): R {
        val start = TimeSource.Monotonic.markNow()
        var result = read()
        var reads = 1
        while (timeOf(result) != frame.timestamp) {
            assertTrue(start.elapsedNow().inWholeMilliseconds < READ_BEHIND_MILLIS, "no read of $frame")
            // Real time, so a browser's runtime gets the page's thread.
            withContext(Dispatchers.Default) { delay(1) }
            result = read()
            reads++
        }
        val behind = if (reads > 1) ", $reads reads" else ""
        log("$what ${frame.name}: ${start.elapsedNow().inWholeMilliseconds} ms$behind")
        return result
    }

    /**
     * Each of [noses], upright fractions of the picture, is in exactly one of [found]'s faces,
     * whose landmarks are where a face's are, and there are no other faces.
     */
    private fun assertFacesAt(found: DetectedFaces, frame: FixtureFrame, noses: List<Offset>) {
        assertEquals(frame.timestamp, found.timestampNanos)
        assertEquals(noses.size, found.faces.size, "faces in $frame: ${found.faces}")
        for (nose in noses) {
            val face = found.faces.singleOrNull { frame.uprightBounds(it).contains(nose) }
            assertNotNull(face, "one face around $nose in $frame: ${found.faces}")
            assertEquals(FaceLandmark.entries.toSet(), face.landmarks.keys)
            val bounds = frame.uprightBounds(face)
            fun at(landmark: FaceLandmark) = frame.upright(face.landmarks.getValue(landmark))
            val leftEye = at(FaceLandmark.LEFT_EYE)
            val rightEye = at(FaceLandmark.RIGHT_EYE)
            val noseFound = at(FaceLandmark.NOSE)
            val mouthLeft = at(FaceLandmark.MOUTH_LEFT)
            val mouthRight = at(FaceLandmark.MOUTH_RIGHT)
            val where = "in $frame: $face"
            // A person facing the camera has their own left on the picture's right.
            assertTrue(leftEye.x > rightEye.x, "eyes $where")
            assertTrue(mouthLeft.x > mouthRight.x, "mouth $where")
            assertTrue(noseFound.y > max(leftEye.y, rightEye.y), "nose below the eyes $where")
            assertTrue(min(mouthLeft.y, mouthRight.y) > noseFound.y, "mouth below the nose $where")
            assertTrue(
                abs(noseFound.x - nose.x) < bounds.width * 0.25f &&
                    abs(noseFound.y - nose.y) < bounds.height * 0.25f,
                "nose at $noseFound, not $nose, $where")
        }
    }

    /** Checks [capability] is one a detector that can't run gives. */
    private fun assertUnavailable(capability: Capability<Unit>) {
        assertTrue(
            capability == Capability.Unsupported ||
                capability == Capability.Unavailable(UnavailableReason.ModelMissing),
            "$capability")
    }

    /** [PortraitFixtureImages.EDGE_TRUTH], a cell to an entry. */
    private fun edgeTruth(): BooleanArray {
        val bits = PortraitFixtureImages.EDGE_TRUTH
        return BooleanArray(TRUTH_COLUMNS * TRUTH_ROWS) { cell ->
            (bits[cell / 8].toInt() shr (7 - cell % 8)) and 1 == 1
        }
    }

    /** Whether a cell within two of [column] and [row] differs from it. */
    private fun nearEdge(truth: BooleanArray, column: Int, row: Int): Boolean {
        val own = truth[row * TRUTH_COLUMNS + column]
        for (y in max(0, row - 2)..min(TRUTH_ROWS - 1, row + 2)) {
            for (x in max(0, column - 2)..min(TRUTH_COLUMNS - 1, column + 2)) {
                if (truth[y * TRUTH_COLUMNS + x] != own) return true
            }
        }
        return false
    }

    /** A picture as one way a camera hands it over, and how to map back to the picture. */
    internal class FixtureFrame(
        /** Says which way, for the log. */
        val name: String,
        /** The frame's timestamp. */
        val timestamp: Long,
        /** The clockwise turn that makes the frame upright. */
        private val turn: Int,
        /** Makes a fresh frame, as each read is of its own. */
        private val make: () -> CameraFrame,
    ) {
        /** A fresh frame. */
        operator fun invoke(): CameraFrame = make()

        /** Upright fractions of the picture, from [point] in frame coordinates. */
        fun upright(point: Offset): Offset = when (turn) {
            90 -> Offset(1f - point.y, point.x)
            180 -> Offset(1f - point.x, 1f - point.y)
            270 -> Offset(point.y, 1f - point.x)
            else -> point
        }

        /** Frame coordinates of [point], upright fractions of the picture. */
        fun toFrame(point: Offset): Offset = when (turn) {
            90 -> Offset(point.y, 1f - point.x)
            180 -> Offset(1f - point.x, 1f - point.y)
            270 -> Offset(1f - point.y, point.x)
            else -> point
        }

        /** [face]'s bounds, upright. */
        fun uprightBounds(face: Face): Rect {
            val a = upright(face.bounds.topLeft)
            val b = upright(face.bounds.bottomRight)
            return Rect(
                min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))
        }

        override fun toString(): String = name
    }

    /**
     * [picture] as each way a camera hands it over: YUV and BGRA, each turned by 0, 90, 180 and
     * 270 degrees, rows padded as a camera's are.
     */
    internal fun frames(picture: Picture): List<FixtureFrame> {
        val frames = mutableListOf<FixtureFrame>()
        var timestamp = 1_000_000_000L
        for (format in FrameFormat.entries) {
            for (turn in listOf(0, 90, 180, 270)) {
                val at = timestamp
                frames += FixtureFrame("$format turned $turn", at, turn) {
                    frame(picture, format, turn, at)
                }
                timestamp += 33_000_000L
            }
        }
        return frames
    }

    /** [picture] as a camera's [format] buffer that turns clockwise by [turn] to be upright. */
    private fun frame(
        picture: Picture,
        format: FrameFormat,
        turn: Int,
        timestamp: Long,
    ): CameraFrame {
        val quarter = turn == 90 || turn == 270
        val width = if (quarter) picture.height else picture.width
        val height = if (quarter) picture.width else picture.height
        // Each buffer pixel's picture pixel: where turning the buffer clockwise takes it.
        fun pixel(x: Int, y: Int): Int {
            val (px, py) = when (turn) {
                90 -> (height - 1 - y) to x
                180 -> (width - 1 - x) to (height - 1 - y)
                270 -> y to (width - 1 - x)
                else -> x to y
            }
            return picture.argb[py * picture.width + px]
        }
        val planes = when (format) {
            FrameFormat.YUV_420 -> {
                val stride = width + PADDING
                val luma = ByteArray(stride * (height - 1) + width)
                val chromaWidth = (width + 1) / 2
                val chromaHeight = (height + 1) / 2
                val chromaStride = chromaWidth * 2 + PADDING
                // V and U interleaved, as NV21 has them.
                val chroma = ByteArray(chromaStride * (chromaHeight - 1) + chromaWidth * 2)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val argb = pixel(x, y)
                        val r = (argb shr 16) and 0xFF
                        val g = (argb shr 8) and 0xFF
                        val b = argb and 0xFF
                        luma[y * stride + x] = clamp(0.299f * r + 0.587f * g + 0.114f * b)
                        if (x % 2 == 0 && y % 2 == 0) {
                            val at = (y / 2) * chromaStride + (x / 2) * 2
                            chroma[at] = clamp(0.5f * r - 0.418688f * g - 0.081312f * b + 128)
                            chroma[at + 1] =
                                clamp(-0.168736f * r - 0.331264f * g + 0.5f * b + 128)
                        }
                    }
                }
                listOf(
                    FramePlane(stride, 1, ArrayPlaneData(luma)),
                    FramePlane(chromaStride, 2, ArrayPlaneData(chroma.copyOfRange(1, chroma.size))),
                    FramePlane(chromaStride, 2, ArrayPlaneData(chroma, chroma.size - 1)))
            }
            FrameFormat.BGRA_8888 -> {
                val stride = width * 4 + PADDING
                val bytes = ByteArray(stride * (height - 1) + width * 4)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val argb = pixel(x, y)
                        val at = y * stride + x * 4
                        bytes[at] = argb.toByte()
                        bytes[at + 1] = (argb shr 8).toByte()
                        bytes[at + 2] = (argb shr 16).toByte()
                        bytes[at + 3] = 0xFF.toByte()
                    }
                }
                listOf(FramePlane(stride, 4, ArrayPlaneData(bytes)))
            }
        }
        return CameraFrame(width, height, format, planes, turn, false, timestamp)
    }

    private companion object {
        /** Bytes at the end of each row, as a camera's buffers often have. */
        const val PADDING = 16

        /** [PortraitFixtureImages.EDGE_TRUTH]'s columns. */
        const val TRUTH_COLUMNS = 120

        /** [PortraitFixtureImages.EDGE_TRUTH]'s rows. */
        const val TRUTH_ROWS = 150

        /** The least overlap of a matte with the truth, away from the outline. */
        const val MIN_MATTE_OVERLAP = 0.85f

        /** How long a detector reads before [closingWhileReadingEndsTheRead] closes it. */
        const val CLOSE_AFTER_MILLIS = 1500L

        /** The longest a detector that reads behind the frames takes to read one, loading included. */
        const val READ_BEHIND_MILLIS = 60_000L

        /** How the photo mode tests store their pictures: as taken, turned, and mirrored. */
        val STORED_AS = listOf(
            MediaOrientation.NORMAL, MediaOrientation.ROTATE_90, MediaOrientation.ROTATE_270,
            MediaOrientation.TRANSPOSE)

        /** How far a colour value moves for a pixel to count as retouched. */
        const val RETOUCHED = 2

        /** How far from a nose, as a share of the picture, its face's retouching reaches. */
        const val FACE_REACH = 0.2f

        /** The fewest pixels of each face that face retouch changes. */
        const val MIN_RETOUCHED = 200

        /** The least share of the person's edges that background blur keeps. */
        const val MIN_PERSON_EDGES = 0.9f

        /** The most share of the background's edges that background blur keeps. */
        const val MAX_BACKGROUND_EDGES = 0.6f

        /** The most any colour value of [a] and [b] differs by. */
        fun channelDifference(a: Int, b: Int): Int = maxOf(
            abs((a shr 16 and 0xFF) - (b shr 16 and 0xFF)),
            abs((a shr 8 and 0xFF) - (b shr 8 and 0xFF)),
            abs((a and 0xFF) - (b and 0xFF)))

        /** How much the pixel of [pixels] at [x] and [y] differs from the next across and down. */
        fun edgeAt(pixels: IntArray, width: Int, x: Int, y: Int): Float {
            val here = pixels[y * width + x]
            return (channelDifference(here, pixels[y * width + x + 1]) +
                channelDifference(here, pixels[(y + 1) * width + x])).toFloat()
        }

        /** [share] as a percentage, for the log. */
        fun percent(share: Float): String = "${(share * 100).roundToInt()}%"

        /** The distance between two points. */
        fun distance(a: Offset, b: Offset): Float = hypot(a.x - b.x, a.y - b.y)

        /** A colour value in a byte. */
        fun clamp(value: Float): Byte = value.roundToInt().coerceIn(0, 255).toByte()
    }
}
