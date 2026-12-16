package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraFrame
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FrameLoopback
import com.xlythe.camera.compose.FrameOptions
import com.xlythe.camera.compose.FrameTransport
import com.xlythe.camera.compose.analyzeFrames
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.streamFrames
import com.xlythe.camera.compose.toImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A desktop camera's frames streamed through the provider's own GStreamer pipeline, from a test
 * pattern, to a loopback peer and to one slower than the camera, which drops off and comes back.
 */
class DesktopFrameStreamingTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun aLoopbackPeerSeesTheCameraLive() = withSession { session ->
        val loopback = FrameLoopback()
        val stream = launch { session.streamFrames(FrameOptions(FrameFormat.BGRA_8888), loopback) }
        val seen = mutableListOf<Long>()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            loopback.frame.value?.let { if (seen.lastOrNull() != it.timestampNanos) seen += it.timestampNanos }
            delay(5)
        }
        stream.cancelAndJoin()
        val frame = loopback.frame.value!!
        val image = frame.toImageBitmap()
        println("DESKTOP loopback: ${seen.size} frames in 2 s, ${image.width}x${image.height}")
        assertEquals(640 to 480, image.width to image.height)
        assertTrue(seen.size in 40..70, "${seen.size} frames in 2 s from a camera at 30")
        assertEquals(seen.sorted(), seen, "in order")
    }

    @Test
    fun aSlowPeerThatReconnectsGetsOnlyFreshFrames() = withSession { session ->
        val slow = SlowPeer(200)
        val first = launch { session.streamFrames(transport = slow) }
        delay(1_500)
        first.cancelAndJoin()
        val lastBefore = slow.frames.last().timestampNanos
        val dropped = slow.frames.drop(1).map { it.droppedFrames }
        println("DESKTOP slow peer: ${slow.frames.size} frames in 1.5 s, dropped between: $dropped")
        assertTrue(slow.frames.size in 5..9, "${slow.frames.size} frames at 200 ms each")
        assertTrue(dropped.all { it in 3..9 }, "about six of a 30 fps camera's frames between each: $dropped")

        // Away for half a second, then back on a stream of its own.
        delay(500)
        val again = SlowPeer(0)
        val second = launch { session.streamFrames(transport = again) }
        delay(500)
        second.cancelAndJoin()
        val firstAfter = again.frames.first().timestampNanos
        println("DESKTOP reconnect: the first frame is ${(firstAfter - lastBefore) / 1_000_000} ms after the last before")
        assertTrue(firstAfter - lastBefore >= 400_000_000L, "no frame from before it came back")
        assertTrue(again.frames.size >= 10, "${again.frames.size} frames in 0.5 s")
    }

    @Test
    fun aSlowPeerHoldsBackNoAnalyzerBesideIt() = withSession { session ->
        val slow = SlowPeer(200)
        val analyzed = java.util.concurrent.atomic.AtomicInteger()
        val stream = launch { session.streamFrames(transport = slow) }
        val analysis = launch {
            session.analyzeFrames(FrameOptions(maxDimension = 320)) { analyzed.incrementAndGet() }
        }
        delay(2_000)
        stream.cancelAndJoin()
        analysis.cancelAndJoin()
        println("DESKTOP beside a slow peer: the analyzer had ${analyzed.get()} frames in 2 s, the peer ${slow.frames.size}")
        assertTrue(analyzed.get() in 40..70, "${analyzed.get()} frames in 2 s from a camera at 30")
        assertTrue(slow.frames.size in 7..12, "${slow.frames.size} frames at 200 ms each")
    }

    /** A peer that takes [millis] for each frame. */
    private class SlowPeer(
        /** How long each frame takes. */
        private val millis: Long,
    ) : FrameTransport {
        /** Each frame it took, in order. */
        val frames: MutableList<CameraFrame> = Collections.synchronizedList(mutableListOf())

        override suspend fun send(frame: CameraFrame) {
            frames += frame
            delay(millis)
        }
    }

    /** Runs [test] on a session with a 640x480 test pattern open, then closes everything. */
    private fun withSession(test: suspend CoroutineScope.(CameraSession) -> Unit) = runBlocking {
        val os = runtime.platform.os
        val record = TestPatternDevices.record(
            os, 1, TestPatternDevices.rawCaps(640 to 480), facing = CameraFacing.BACK)
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true pattern=ball"))
        val provider = DesktopCameraProvider(GrantedSystem(os), devices, GstStreamFactory(runtime, devices))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope)
        try {
            assertIs<CameraSessionState.Open>(session.open(provider.cameras.value.single().id))
            test(session)
        } finally {
            session.close()
            scope.cancel()
            provider.close()
        }
    }
}
