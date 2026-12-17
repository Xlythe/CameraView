package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FrameAnalysisTest {
    /** A session on [provider] that lives as long as the test, with its loop running. */
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(provider, backgroundScope).also { runCurrent() }

    /** Opens [camera], and has the fake open it with [frames] as its frame source. */
    private fun TestScope.openWith(
        session: CameraSession,
        provider: FakeCameraProvider,
        camera: CameraInfo,
        frames: FrameSource?,
    ): FramedCamera {
        val result = async { session.open(camera.id) }
        runCurrent()
        val open = provider.opens.last()
        val opened = FramedCamera(frames)
        open.callback.onOpened(opened, camera.formats.first(), PHONE_CAPABILITIES)
        runCurrent()
        assertTrue(result.isCompleted)
        return opened
    }

    @Test
    fun framesComeOnceACameraIsOpen() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        val seen = mutableListOf<Long>()
        backgroundScope.launch { session.analyzeFrames { seen += it.timestampNanos } }
        runCurrent()
        assertTrue(source.starts.isEmpty(), "nothing to analyze before a camera opens")

        openWith(session, provider, BACK, source)
        val started = source.starts.single()
        assertEquals(FrameOptions(), started.options)
        started.offer(1)
        started.offer(2)
        assertEquals(listOf(1L, 2L), seen)
    }

    @Test
    fun theOptionsAskedForReachThePlatform() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        val options = FrameOptions(FrameFormat.BGRA_8888, maxDimension = 320)
        backgroundScope.launch { session.analyzeFrames(options) {} }
        openWith(session, provider, BACK, source)
        assertEquals(options, source.starts.single().options)
    }

    @Test
    fun aFrameIsOnlyValidInsideItsCall() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        var kept: CameraFrame? = null
        var bytes = 0
        backgroundScope.launch {
            session.analyzeFrames { frame ->
                kept = frame
                bytes = frame.planes.single().copyTo(ByteArray(frame.planes.single().size))
            }
        }
        openWith(session, provider, BACK, source)
        source.starts.single().offer(1)
        assertEquals(4, bytes)
        assertFailsWith<IllegalStateException> { kept!!.planes }
    }

    @Test
    fun aFrameThatComesDuringACallIsDropped() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        val seen = mutableListOf<Long>()
        backgroundScope.launch {
            session.analyzeFrames { frame ->
                seen += frame.timestampNanos
                // As a platform's second thread may hand one over while this runs.
                if (frame.timestampNanos == 1L) source.starts.single().offer(2)
            }
        }
        openWith(session, provider, BACK, source)
        source.starts.single().offer(1)
        source.starts.single().offer(3)
        assertEquals(listOf(1L, 3L), seen)
    }

    @Test
    fun cancellingStopsTheFramesForGood() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        val seen = mutableListOf<Long>()
        val analysis = backgroundScope.launch { session.analyzeFrames { seen += it.timestampNanos } }
        openWith(session, provider, BACK, source)
        val started = source.starts.single()
        started.offer(1)
        analysis.cancel()
        runCurrent()
        assertTrue(started.closed, "the platform stops streaming frames")
        started.offer(2)
        assertEquals(listOf(1L), seen)
    }

    @Test
    fun analysisFollowsTheSessionFromCameraToCamera() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val back = FakeFrameSource()
        val front = FakeFrameSource()
        val seen = mutableListOf<Long>()
        backgroundScope.launch { session.analyzeFrames { seen += it.timestampNanos } }
        openWith(session, provider, BACK, back)
        back.starts.single().offer(1)

        session.close()
        runCurrent()
        assertTrue(back.starts.single().closed, "a closed camera's frames stop")
        assertNull(session.frameSource.value)

        openWith(session, provider, FRONT, front)
        front.starts.single().offer(2)
        back.starts.single().offer(3)
        assertEquals(listOf(1L, 2L), seen)
    }

    @Test
    fun aCameraWithNoFramesGivesNone() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val seen = mutableListOf<CameraFrame>()
        val analysis = backgroundScope.launch { session.analyzeFrames { seen += it } }
        openWith(session, provider, BACK, frames = null)
        assertTrue(analysis.isActive, "it waits for a camera that has frames")
        assertTrue(seen.isEmpty())
    }

    @Test
    fun anAnalyzerThatThrowsEndsTheAnalysisWithItsFailure() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        val failure = IllegalArgumentException("can't read this")
        val calls = mutableListOf<Long>()
        val analysis = async {
            runCatching {
                session.analyzeFrames {
                    calls += it.timestampNanos
                    throw failure
                }
            }.exceptionOrNull()
        }
        openWith(session, provider, BACK, source)
        val started = source.starts.single()
        started.offer(1)
        started.offer(2)
        runCurrent()
        // The JVM's coroutines may rethrow a copy, with the stack of where it was rethrown.
        val thrown = analysis.await()
        assertTrue(thrown is IllegalArgumentException && thrown.message == failure.message,
            "$thrown")
        assertTrue(started.closed)
        assertEquals(listOf(1L), calls)
    }

    @Test
    fun severalAnalysesShareOneStartOfTheCamerasFrames() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val source = FakeFrameSource()
        openWith(session, provider, BACK, source)
        val first = backgroundScope.launch { session.analyzeFrames {} }
        runCurrent()
        val second = backgroundScope.launch { session.analyzeFrames {} }
        runCurrent()
        assertTrue(first.isActive && second.isActive, "both analyze at once")
        assertEquals(1, source.starts.size, "the camera's frames start once for both")

        first.cancel()
        second.cancel()
        runCurrent()
        assertTrue(source.starts.single().closed, "and stop once neither takes them")
    }

    @Test
    fun eachFrameSaysHowManyTheCameraCapturedThatTheAnalyzerMissed() = runTest {
        val dropped = mutableListOf<Int>()
        val gate = FrameGate({ dropped += it.droppedFrames }, CompletableDeferred())
        for (sequence in listOf(10L, 11L, 15L, 40L)) gate.onFrame(fakeFrame(sequence, sequence))
        // A camera that switched counts from its own start.
        gate.onFrame(fakeFrame(41, sequence = 2))
        gate.onFrame(fakeFrame(42, sequence = 4))
        assertEquals(listOf(0, 0, 3, 24, 0, 1), dropped)
    }

    @Test
    fun aPlatformThatCantCountItsFramesCountsTheOnesTheGateTurnedAway() = runTest {
        val dropped = mutableListOf<Int>()
        lateinit var gate: FrameGate
        gate = FrameGate({ frame ->
            dropped += frame.droppedFrames
            // Two come while this runs, as a platform's second thread may hand them over.
            if (frame.timestampNanos == 1L) repeat(2) { gate.onFrame(fakeFrame(9)) }
        }, CompletableDeferred())
        gate.onFrame(fakeFrame(1))
        gate.onFrame(fakeFrame(2))
        gate.onFrame(fakeFrame(3))
        assertEquals(listOf(0, 2, 0), dropped)
    }

    @Test
    fun aFrameSaysWhatThePlatformSaidOfItsCapture() {
        val frame = fakeFrame(1, details = FrameDetails(8_333_333L, 640, 2.5f))
        assertEquals(8_333_333L, frame.exposureTimeNanos)
        assertEquals(640, frame.iso)
        assertEquals(2.5f, frame.focusDistanceDiopters)
        val silent = fakeFrame(2)
        assertNull(silent.exposureTimeNanos)
        assertNull(silent.iso)
        assertNull(silent.focusDistanceDiopters)
        assertEquals(0, silent.droppedFrames)
    }

    @Test
    fun aGateClosedBetweenCallsReturnsAtOnce() = runTest {
        val seen = mutableListOf<Long>()
        val gate = FrameGate({ seen += it.timestampNanos }, CompletableDeferred())
        gate.onFrame(fakeFrame(1))
        gate.close()
        gate.onFrame(fakeFrame(2))
        assertEquals(listOf(1L), seen)
        assertEquals(1, gate.analyzedFrames)
    }
}

/** A camera the fake opened, with frames to analyze from [frames]. */
internal class FramedCamera(override val frames: FrameSource?) : OpenedCamera {
    override fun close() = Unit
}

/** A platform's frames, which a test hands over one at a time with [Started.offer]. */
internal class FakeFrameSource : FrameSource {
    /** Every start, in order. */
    val starts = mutableListOf<Started>()

    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable =
        Started(options, sink).also { starts += it }

    /** One start, until it's closed. */
    class Started(
        /** What was asked of the frames. */
        val options: FrameOptions,
        /** Where frames go. */
        private val sink: FrameSink,
    ) : AutoCloseable {
        /** Whether it was closed. */
        var closed = false
            private set

        /** Hands the sink a frame taken at [timestampNanos], unless closed. */
        fun offer(timestampNanos: Long) {
            offer(fakeFrame(timestampNanos))
        }

        /** Hands the sink [frame], unless closed. */
        fun offer(frame: CameraFrame) {
            if (!closed) sink.onFrame(frame)
        }

        override fun close() {
            closed = true
        }
    }
}

/**
 * A 1x1 BGRA frame taken at [timestampNanos], the camera's [sequence]th, or with no number where
 * that's -1, and captured as [details] says otherwise.
 */
internal fun fakeFrame(
    timestampNanos: Long,
    sequence: Long = -1,
    details: FrameDetails = FrameDetails(sequence = sequence),
): CameraFrame = CameraFrame(
    1, 1, FrameFormat.BGRA_8888,
    listOf(FramePlane(4, 4, ArrayPlaneData(byteArrayOf(1, 2, 3, -1)))),
    rotationDegrees = 90, mirrored = false, timestampNanos = timestampNanos, details = details)
