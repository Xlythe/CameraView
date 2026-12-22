package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * AR through the session: it starts the platform's AR on the open camera only where the camera
 * says it can, rules out everything else while it runs, hands the platform's frames, hit tests
 * and anchors through, and ends with the caller, the camera or the platform.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArSessionTest {
    /** A phone whose back camera runs AR with depth. */
    private val arPhone = PHONE_CAPABILITIES.copy(
        ar = Capability.Supported(Unit), arDepth = Capability.Supported(Unit))

    /** A platform's AR that a test drives by hand. */
    private class FakeAr : PlatformAr, RunningAr {
        /** Who hears of frames, once started. */
        var listener: ArListener? = null

        /** How many times AR started and stopped. */
        var starts = 0
        var stops = 0

        /** What the hit test finds. */
        var hit: ArHit? = null

        /** The points hit tests were asked for. */
        val hitTests = mutableListOf<Offset>()

        /** The anchors kept now. */
        val anchors = mutableListOf<ArAnchor>()

        override fun start(listener: ArListener): RunningAr {
            starts++
            this.listener = listener
            return this
        }

        override suspend fun hitTest(framePoint: Offset): ArHit? {
            hitTests += framePoint
            return hit
        }

        override suspend fun addAnchor(pose: ArPose): ArAnchor =
            ArAnchor(anchors.size.toLong() + 1).also { anchors += it }

        override fun removeAnchor(anchor: ArAnchor) {
            anchors -= anchor
        }

        override fun stop() {
            stops++
        }
    }

    /** A session whose back camera is open with [ar], able to do [capabilities]. */
    private fun TestScope.openWith(
        ar: FakeAr?,
        capabilities: CameraCapabilities = arPhone,
    ): Pair<CameraSession, FakeCameraProvider> {
        val provider = FakeCameraProvider()
        val session = CameraSession(provider, backgroundScope).also { runCurrent() }
        val result = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last().succeed(
            capabilities = capabilities, ar = ar, frames = FakeFrameSource())
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
        return session to provider
    }

    /** The open session's capabilities. */
    private val CameraSession.capabilities: CameraCapabilities
        get() = (state.value as CameraSessionState.Open).capabilities

    @Test
    fun arRunsOnTheOpenCameraAndHandsThePlatformThrough() = runTest {
        val platform = FakeAr()
        val (session, _) = openWith(platform)
        val hitPose = ArPose(0f, -1f, -2f, 0f, 0f, 0f, 1f)
        platform.hit = ArHit(hitPose, 2.2f, ArSurface.HORIZONTAL_PLANE)
        val handed = CompletableDeferred<ArSession>()
        val done = CompletableDeferred<Unit>()
        val run = async {
            session.runAr { ar ->
                handed.complete(ar)
                done.await()
            }
        }
        runCurrent()
        val ar = handed.getCompleted()
        assertEquals(1, platform.starts)
        assertEquals(ArTracking.INITIALIZING, ar.tracking.value)

        // Everything else the camera does waits for AR to end, and analysis has no frames.
        assertEquals(Capability.Unavailable(UnavailableReason.Combination), session.capabilities.photo)
        assertEquals(Capability.Unavailable(UnavailableReason.Combination), session.capabilities.video)
        assertEquals(Capability.Supported(Unit), session.capabilities.ar)
        assertNull(session.frameSource.value)

        // The platform's frames, hit tests and anchors reach the app as they are.
        val anchor = assertNotNull(ar.addAnchor(hitPose))
        val frame = ArFrame(
            timestampNanos = 42L,
            tracking = ArTracking.TRACKING,
            camera = ArPose(0f, 0f, 0f, 0f, 0f, 0f, 1f),
            anchors = listOf(TrackedAnchor(anchor, hitPose, Offset(0.5f, 0.75f))),
            depth = null)
        platform.listener!!.onFrame(frame)
        assertSame(frame, ar.frame.value)
        assertEquals(ArTracking.TRACKING, ar.tracking.value)
        assertSame(platform.hit, ar.hitTest(Offset(0.5f, 0.75f)))
        assertEquals(listOf(Offset(0.5f, 0.75f)), platform.hitTests)
        ar.removeAnchor(anchor)
        assertTrue(platform.anchors.isEmpty())

        // Once the caller is done, AR stops and the camera does everything again.
        done.complete(Unit)
        runCurrent()
        run.getCompleted()
        assertEquals(1, platform.stops)
        assertEquals(ArTracking.STOPPED, ar.tracking.value)
        assertEquals(Capability.Supported(Unit), session.capabilities.photo)
        assertNotNull(session.frameSource.value)
        // An ended session reaches the platform no more.
        assertNull(ar.hitTest(Offset(0.5f, 0.5f)))
        assertNull(ar.addAnchor(hitPose))
        assertEquals(1, platform.hitTests.size)
    }

    @Test
    fun closingTheCameraEndsAr() = runTest {
        val platform = FakeAr()
        val (session, _) = openWith(platform)
        val handed = CompletableDeferred<ArSession>()
        val run = async { session.runAr { handed.complete(it); awaitCancellation() } }
        runCurrent()
        session.close()
        runCurrent()
        run.getCompleted()
        assertEquals(1, platform.stops)
        assertEquals(ArTracking.STOPPED, handed.getCompleted().tracking.value)
    }

    @Test
    fun thePlatformEndingArEndsTheRun() = runTest {
        val platform = FakeAr()
        val (session, _) = openWith(platform)
        val run = async { session.runAr { awaitCancellation() } }
        runCurrent()
        platform.listener!!.onStopped()
        runCurrent()
        run.getCompleted()
        assertEquals(1, platform.stops)
        assertEquals(Capability.Supported(Unit), session.capabilities.photo)
    }

    @Test
    fun theBlocksOwnTimeoutIsRethrown() = runTest {
        val platform = FakeAr()
        val (session, _) = openWith(platform)
        val run = async { runCatching { session.runAr { withTimeout(1_000) { awaitCancellation() } } } }
        advanceTimeBy(2_000)
        runCurrent()
        assertIs<TimeoutCancellationException>(run.getCompleted().exceptionOrNull())
        assertEquals(1, platform.stops)
    }

    @Test
    fun arIsRefusedWhereTheCameraCantRunIt() = runTest {
        val platform = FakeAr()
        for (capability in listOf(
            Capability.Unsupported,
            Capability.NotImplemented,
            Capability.Unavailable(UnavailableReason.RuntimeMissing),
        )) {
            val (session, _) = openWith(platform, arPhone.copy(ar = capability))
            val run = async { runCatching { session.runAr { awaitCancellation() } } }
            runCurrent()
            assertIs<IllegalStateException>(run.getCompleted().exceptionOrNull())
        }
        assertEquals(0, platform.starts)
    }

    @Test
    fun arWaitsForNoOtherRun() = runTest {
        val platform = FakeAr()
        val (session, _) = openWith(platform)
        val first = async { session.runAr { awaitCancellation() } }
        runCurrent()
        assertFailsWith<IllegalStateException> { session.runAr { } }
        assertEquals(1, platform.starts)
        first.cancel()
        runCurrent()
        assertEquals(1, platform.stops)
    }

    @Test
    fun aPhotoModeRulesOutAr() {
        val inMode = arPhone.inPhotoMode()
        assertEquals(Capability.Unavailable(UnavailableReason.Combination), inMode.ar)
        assertEquals(Capability.Unavailable(UnavailableReason.Combination), inMode.arDepth)
    }

    @Test
    fun aPoseTurnsIntoTheMatrixItCameFrom() {
        // A quarter turn about y, then a step: x goes to -z.
        val half = sqrt(0.5f)
        val pose = ArPose(1f, 2f, 3f, 0f, half, 0f, half)
        val m = pose.toMatrix()
        assertClose(floatArrayOf(0f, 0f, -1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 2f, 3f, 1f), m)
        val back = ArPose.fromMatrix(m)
        assertClose(
            floatArrayOf(pose.x, pose.y, pose.z, pose.qx, pose.qy, pose.qz, pose.qw),
            floatArrayOf(back.x, back.y, back.z, back.qx, back.qy, back.qz, back.qw))
        // Every branch of the conversion: half turns about x, y and z.
        for (turn in listOf(
            ArPose(0f, 0f, 0f, 1f, 0f, 0f, 0f),
            ArPose(0f, 0f, 0f, 0f, 1f, 0f, 0f),
            ArPose(0f, 0f, 0f, 0f, 0f, 1f, 0f),
        )) {
            assertClose(turn.toMatrix(), ArPose.fromMatrix(turn.toMatrix()).toMatrix())
        }
    }

    @Test
    fun depthIsReadAtPointsOfTheFrame() {
        // A 4 x 2 grid reaching a sixth past the frame's top and bottom, as a 4:3 depth image
        // does over a frame cropped to 16:9.
        val depth = ArDepth(
            timestampNanos = 7L,
            width = 4,
            height = 2,
            frameBounds = Rect(0f, -1f / 6, 1f, 7f / 6),
            metres = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 0f, 8f))
        assertEquals(2f, depth[1, 0])
        assertEquals(1f, depth.at(Offset(0.1f, 0.2f)))
        assertEquals(4f, depth.at(Offset(0.9f, 0.4f)))
        assertEquals(8f, depth.at(Offset(0.9f, 0.6f)))
        // Unmeasured, and outside the grid.
        assertNull(depth.at(Offset(0.6f, 0.9f)))
        assertNull(depth.at(Offset(1.2f, 0.5f)))
        assertNull(depth.at(Offset(0.5f, -0.3f)))
        assertFailsWith<IllegalArgumentException> { depth[4, 0] }
    }

    @Test
    fun aWorldPointProjectsWhereItsRayWasCast() {
        // A camera at (1, 0, 0) looking down -z, with a focal length of the frame's width and
        // its axis a little right of the middle and a little above it.
        val pose = ArPose(1f, 0f, 0f, 0f, 0f, 0f, 1f).toMatrix()
        val intrinsics = floatArrayOf(1f, 1.5f, 0.55f, 0.45f, 0f)
        // On the axis.
        assertEquals(Offset(0.55f, 0.45f), projectToFrame(pose, intrinsics, 1f, 0f, -2f))
        // Right and up of the axis, at 2 m: a quarter of the focal length across, and up the frame.
        val point = assertNotNull(projectToFrame(pose, intrinsics, 1.5f, 0.5f, -2f))
        assertEquals(0.8f, point.x, 1e-5f)
        assertEquals(0.45f - 0.25f * 1.5f, point.y, 1e-5f)
        // Behind the camera.
        assertNull(projectToFrame(pose, intrinsics, 1f, 0f, 1f))
    }

    @Test
    fun aDepthImageLandsOnTheFrameAsTheTextureDoes() {
        // A 3 x 2 image whose rows the texture holds from its bottom, as GL counts, over a frame
        // read from its top: the image's first row is the frame's last.
        val millimetres = shortArrayOf(1000, 2000, 3000, 4000, 5000, -1)
        val flipped = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        val depth = depthInFrame(9L, 3, 2, millimetres, flipped)
        assertEquals(3, depth.width)
        assertEquals(2, depth.height)
        assertEquals(Rect(0f, 0f, 1f, 1f), depth.frameBounds)
        // The frame's top row is the image's second, and 0xFFFF reads as 65.535 m, not -1.
        assertEquals(4f, depth[0, 0])
        assertEquals(65.535f, depth[2, 0], 1e-3f)
        assertEquals(1f, depth[0, 1])
        assertEquals(5f, depth.at(Offset(0.5f, 0.2f)))

        // Held a quarter turn round, the image's rows run down the frame.
        val turned = floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f)
        val across = depthInFrame(9L, 3, 2, millimetres, turned)
        assertEquals(2, across.width)
        assertEquals(3, across.height)
        assertEquals(Rect(0f, 0f, 1f, 1f), across.frameBounds)
    }

    private fun assertClose(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertTrue(abs(expected[i] - actual[i]) < 1e-5f, "[$i]: ${expected[i]} != ${actual[i]}")
        }
    }
}
