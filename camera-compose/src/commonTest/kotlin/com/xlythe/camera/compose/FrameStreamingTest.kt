package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Streaming a session's frames to a transport: copies that outlive the camera's call, a slow
 * peer that gets the newest frame and a count of the rest rather than a queue, a peer that's
 * gone ending the stream and the capture with it, and a reconnected peer that never sees a
 * frame from before it came back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FrameStreamingTest : PlatformTest() {
    /** A session on a fake camera streaming from [source], open. */
    private fun TestScope.openOn(source: FrameSource): CameraSession {
        val provider = FakeCameraProvider()
        val session = CameraSession(provider, backgroundScope)
        runCurrent()
        val opened = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.single().callback.onOpened(FramedCamera(source), BACK.formats.first(), PHONE_CAPABILITIES)
        runCurrent()
        assertTrue(opened.isCompleted)
        return session
    }

    /** A transport that records each frame and holds the stream on [gate] while it's set. */
    private class Peer : FrameTransport {
        /** Each frame sent, in order. */
        val frames = mutableListOf<CameraFrame>()

        /** What the next send waits on, or null for none. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun send(frame: CameraFrame) {
            frames += frame
            gate?.await()
        }
    }

    @Test
    fun eachFrameSentIsACopyThatOutlivesTheCamerasCall() = runTest {
        val source = FakeFrameSource()
        val session = openOn(source)
        val peer = Peer()
        backgroundScope.launch { session.streamFrames(transport = peer) }
        runCurrent()

        source.starts.single().offer(fakeFrame(7))
        runCurrent()

        val sent = peer.frames.single()
        assertEquals(7L, sent.timestampNanos)
        assertEquals(90, sent.rotationDegrees)
        val bytes = ByteArray(4)
        sent.planes.single().copyTo(bytes)
        assertContentEquals(byteArrayOf(1, 2, 3, -1), bytes)
    }

    @Test
    fun aSlowPeerGetsTheNewestFrameAndACountOfThoseItMissed() = runTest {
        val source = FakeFrameSource()
        val session = openOn(source)
        val peer = Peer().apply { gate = CompletableDeferred() }
        backgroundScope.launch { session.streamFrames(transport = peer) }
        runCurrent()
        val started = source.starts.single()

        started.offer(1)
        runCurrent()
        // The peer is still taking frame 1: these wait in one place, newest first.
        started.offer(2)
        started.offer(3)
        started.offer(4)
        runCurrent()
        assertEquals(listOf(1L), peer.frames.map { it.timestampNanos })

        peer.gate!!.complete(Unit)
        peer.gate = null
        runCurrent()
        assertEquals(listOf(1L, 4L), peer.frames.map { it.timestampNanos })
        assertEquals(2, peer.frames.last().droppedFrames, "frames 2 and 3, which it was too slow for")
    }

    @Test
    fun aPeerThatsGoneEndsTheStreamAndTheCapture() = runTest {
        val source = FakeFrameSource()
        val session = openOn(source)
        val gone = IllegalStateException("The peer hung up")
        val stream = backgroundScope.async {
            runCatching { session.streamFrames { throw gone } }.exceptionOrNull()
        }
        runCurrent()
        val started = source.starts.single()

        started.offer(1)
        runCurrent()

        val failure = stream.await()
        assertIs<IllegalStateException>(failure)
        assertEquals(gone.message, failure.message)
        assertTrue(started.closed, "the camera stops handing over frames")
    }

    @Test
    fun aPeerThatReconnectsNeverGetsAFrameFromBeforeItCameBack() = runTest {
        val source = FakeFrameSource()
        val session = openOn(source)
        val slow = Peer().apply { gate = CompletableDeferred() }
        val first = backgroundScope.launch { session.streamFrames(transport = slow) }
        runCurrent()
        val firstStart = source.starts.single()
        firstStart.offer(1)
        runCurrent()
        firstStart.offer(2)
        runCurrent()

        // It drops off while frame 2 waits for it, then comes back on a new stream.
        first.cancel()
        runCurrent()
        assertTrue(firstStart.closed, "no capture is left running for the stream that ended")
        val again = Peer()
        backgroundScope.launch { session.streamFrames(transport = again) }
        runCurrent()
        val secondStart = source.starts.last()
        assertEquals(2, source.starts.size)
        secondStart.offer(5)
        runCurrent()

        assertEquals(listOf(1L), slow.frames.map { it.timestampNanos })
        assertEquals(listOf(5L), again.frames.map { it.timestampNanos })
    }

    @Test
    fun aSlowPeerNeverHoldsBackAnAnalyzerBesideIt() = runTest {
        val source = FakeFrameSource()
        val session = openOn(source)
        val peer = Peer().apply { gate = CompletableDeferred() }
        backgroundScope.launch { session.streamFrames(transport = peer) }
        val analyzed = MutableStateFlow(emptyList<Long>())
        val wanted = CompletableDeferred<Unit>()
        backgroundScope.launch {
            session.analyzeFrames(FrameOptions(maxDimension = 1)) { frame ->
                analyzed.update { it + frame.timestampNanos }
                if (frame.timestampNanos == 5L) wanted.complete(Unit)
            }
        }
        runCurrent()
        val started = source.starts.single()

        // Each frame waits until the analyzer, on a thread of its own, has had the one before.
        // The peer takes frame 1 before the next one arrives, then stays held by its gate.
        for (frame in 1L..5L) {
            started.offer(fakeFrame(frame, sequence = frame))
            waitFor { frame in analyzed.value }
            if (frame == 1L) waitFor { peer.frames.isNotEmpty() }
        }
        wanted.await()

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), analyzed.value)
        assertEquals(listOf(1L), peer.frames.map { it.timestampNanos }, "the peer still takes frame 1")
        peer.gate!!.complete(Unit)
        peer.gate = null
        waitFor { peer.frames.size == 2 }
        assertEquals(5L, peer.frames.last().timestampNanos)
        assertEquals(3, peer.frames.last().droppedFrames, "frames 2 to 4, which it was too slow for")
    }

    /** Waits, on the wall clock, for [done], which threads of the hub's make true. */
    private suspend fun waitFor(done: () -> Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (!done()) delay(5) }
        }
    }

    @Test
    fun aLoopbackShowsEachFrameAfterItsDelay() = runTest {
        val source = FakeFrameSource()
        val session = openOn(source)
        val loopback = FrameLoopback(delayMillis = 100)
        backgroundScope.launch { session.streamFrames(transport = loopback) }
        runCurrent()

        source.starts.single().offer(fakeFrame(9))
        runCurrent()
        assertNull(loopback.frame.value, "nothing has arrived before the link's delay")
        advanceTimeBy(101)
        assertEquals(9L, loopback.frame.value?.timestampNanos)
    }

    @Test
    fun aFrameDrawsAsItCameFromTheCamera() {
        // Two pixels side by side, blue then red, in BGRA.
        val frame = CameraFrame(
            2, 1, FrameFormat.BGRA_8888,
            listOf(FramePlane(8, 4, ArrayPlaneData(byteArrayOf(-1, 0, 0, -1, 0, 0, -1, -1)))),
            rotationDegrees = 0, mirrored = false, timestampNanos = 0)

        val image = frame.toImageBitmap()

        assertEquals(2 to 1, image.width to image.height)
        val pixels = IntArray(2)
        image.readPixels(pixels)
        assertEquals(listOf(0xFF0000FF.toInt(), 0xFFFF0000.toInt()), pixels.toList())
    }
}
