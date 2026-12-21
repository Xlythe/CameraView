package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The portrait contract in the browser, with onnxruntime-web and OpenCV's model zoo on the page,
 * where the run names the models' folder with `-Pcameraview.models=<folder>`. Without it, the
 * contract holds each detector to saying its models are missing.
 */
class WebPortraitContractTest : PortraitContract() {
    override fun blocking(block: suspend CoroutineScope.() -> Unit): TestResult =
        runTest(timeout = 300.seconds) { block() }

    /** Whether the page has the runtime and names the models. */
    private val hasModels = pageHasModels()

    override fun decode(jpeg: ByteArray): Picture {
        val image = WebPictures.decodePicture(jpeg, MimeType.JPEG)
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        return Picture(image.width, image.height, pixels)
    }

    override val faceAvailability: Capability<Unit> = expected()

    override val handAvailability: Capability<Unit> = expected()

    override val matteAvailability: Capability<Unit> = expected()

    /**
     * A browser's reader returns what it last found: nothing, at [Long.MIN_VALUE], before its
     * first frame is read, and then what it found in an earlier frame, which its time names,
     * while it reads the frame it was just handed.
     */
    @Test
    fun aReadGivesAnEarlierFramesResultAndSaysWhich() = blocking {
        if (!hasModels) return@blocking log("no models on the page, so no detector reads")
        val crew = frames(decode(PortraitFixtureImages.CREW))
        FaceDetector().use { detector ->
            val none = detector.detect(crew[0]())
            assertEquals(Long.MIN_VALUE, none.timestampNanos)
            assertTrue(none.faces.isEmpty())
            readOf(crew[0], { it.timestampNanos }) { detector.detect(crew[0]()) }
            val behind = detector.detect(crew[1]())
            assertEquals(crew[0].timestamp, behind.timestampNanos)
            assertEquals(3, behind.faces.size)
        }
        val wave = frames(decode(PortraitFixtureImages.WAVE))
        HandDetector().use { detector ->
            val none = detector.detect(wave[0]())
            assertEquals(Long.MIN_VALUE, none.timestampNanos)
            assertTrue(none.hands.isEmpty())
            readOf(wave[0], { it.timestampNanos }) { detector.detect(wave[0]()) }
            val behind = detector.detect(wave[1]())
            assertEquals(wave[0].timestamp, behind.timestampNanos)
            assertEquals(1, behind.hands.size)
        }
        val edge = frames(decode(PortraitFixtureImages.EDGE))
        PersonSegmenter().use { segmenter ->
            val none = segmenter.segment(edge[0]())
            assertEquals(Long.MIN_VALUE, none.timestampNanos)
            assertEquals(0, none.width * none.height)
            readOf(edge[0], { it.timestampNanos }) { segmenter.segment(edge[0]()) }
            val behind = segmenter.segment(edge[1]())
            assertEquals(edge[0].timestamp, behind.timestampNanos)
            assertTrue(behind.width * behind.height > 0)
        }
    }

    /** Reads until [read] gives [frame]'s own result, as its time, from [timeOf], says. */
    private suspend fun <R> readOf(frame: FixtureFrame, timeOf: (R) -> Long, read: () -> R) {
        val start = TimeSource.Monotonic.markNow()
        while (timeOf(read()) != frame.timestamp) {
            assertTrue(start.elapsedNow().inWholeSeconds < READ_SECONDS, "no read of $frame")
            // Real time, so the runtime gets the page's thread.
            withContext(Dispatchers.Default) { delay(1) }
        }
    }

    /** Every detector runs where the models are on the page, and none does where they aren't. */
    private fun expected(): Capability<Unit> =
        if (hasModels) Capability.Supported(Unit)
        else Capability.Unavailable(UnavailableReason.ModelMissing)

    private companion object {
        /** How long a frame's read may take, its model's loading included, on a slow machine. */
        const val READ_SECONDS = 60L
    }
}

/** Whether the page has onnxruntime-web and names the models' folder, as karma.config.d sets it up. */
private fun pageHasModels(): Boolean =
    js("typeof globalThis.ort === 'object' && typeof globalThis['com.xlythe.camera.models'] === 'string'")
