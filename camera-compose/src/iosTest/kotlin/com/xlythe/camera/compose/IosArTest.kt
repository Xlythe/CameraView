@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.Devices.threeLensPhone
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AR on iOS, against a stand-in for ARKit, which the simulator doesn't run: where it's offered,
 * how ARKit's frames, hits and depth map onto the shared types, and how the camera passes from
 * its own capture session to ARKit and back.
 */
class IosArTest {
    /** A back camera's capabilities before AR is weighed. */
    private val back = CameraCapabilities(
        photo = Capability.Supported(Unit),
        video = Capability.Supported(Unit),
        audio = Capability.Supported(Unit),
        zoomRatio = Capability.Unsupported,
        exposureCompensation = Capability.Unsupported,
    )

    /** The stand-in for ARKit. */
    private val world = FakeWorld()

    /** The stand-in for AVFoundation. */
    private val system = FakeCaptureSystem(threeLensPhone)

    /** The session queue, run by hand. */
    private val queue = ManualQueue()

    /** The main thread, run by hand. */
    private val main = ManualQueue()

    /** The provider, with ARKit's stand-in. */
    private val provider = IosCameraProvider(system, queue, main, world = world)

    @Test
    fun theSimulatorCantTrackTheWorld() {
        val ar = back.withArOf(CameraFacing.BACK, ArKitWorld)
        assertEquals(Capability.Unsupported, ar.ar)
        assertEquals(Capability.Unsupported, ar.arDepth)
    }

    @Test
    fun aFrontCameraNeverRunsAr() {
        val ar = back.withArOf(CameraFacing.FRONT, FakeWorld(isDepthSupported = true))
        assertEquals(Capability.Unsupported, ar.ar)
        assertEquals(Capability.Unsupported, ar.arDepth)
    }

    /** A back camera runs AR where the device tracks the world, with depth where it has LiDAR. */
    @Test
    fun aBackCameraRunsArAndMeasuresDepthWithLidar() {
        val withoutLidar = back.withArOf(CameraFacing.BACK, FakeWorld())
        assertEquals(Capability.Supported(Unit), withoutLidar.ar)
        assertEquals(Capability.Unsupported, withoutLidar.arDepth)
        val withLidar = back.withArOf(CameraFacing.BACK, FakeWorld(isDepthSupported = true))
        assertEquals(Capability.Supported(Unit), withLidar.arDepth)
        assertEquals(
            Capability.Unsupported, back.withArOf(CameraFacing.BACK, FakeWorld(isSupported = false)).ar)
    }

    /**
     * A tracked frame carries ARKit's camera, and each anchor where ARKit has it and where it
     * shows in the frame: straight ahead in the middle, and off to the right and up as ARKit's
     * intrinsics put it, the image's top at 0.
     */
    @Test
    fun aTrackedFrameCarriesTheCameraAndWhereEachAnchorShows() {
        val ahead = ArAnchor(1)
        val right = ArAnchor(2)
        val up = ArAnchor(3)
        val lost = ArAnchor(4)
        val frame = frame(
            ArTracking.TRACKING,
            camera = translation(0f, 1.5f, 0f),
            anchors = mapOf(
                "a" to translation(0f, 1.5f, -2f),
                "r" to translation(0.5f, 1.5f, -1f),
                "u" to translation(0f, 2f, -1f),
            ))

        val ar = arFrameOf(frame, listOf(ahead to "a", right to "r", up to "u", lost to "gone"))

        assertEquals(ArTracking.TRACKING, ar.tracking)
        assertEquals(1.5f, assertNotNull(ar.camera).y)
        assertEquals(1_000L, ar.timestampNanos)
        val byAnchor = ar.anchors.associateBy { it.anchor }
        assertEquals(-2f, assertNotNull(byAnchor.getValue(ahead).pose).z)
        assertClose(Offset(0.5f, 0.5f), byAnchor.getValue(ahead).framePoint)
        // Half a metre across at a metre is 500 pixels at fx 1000, of 1920.
        assertClose(Offset(0.5f + 500f / 1920f, 0.5f), byAnchor.getValue(right).framePoint)
        // Half a metre up at a metre is 500 pixels up at fy 1000, of 1080.
        assertClose(Offset(0.5f, 0.5f - 500f / 1080f), byAnchor.getValue(up).framePoint)
        assertNull(byAnchor.getValue(lost).pose, "an anchor ARKit doesn't have is lost")
        assertNull(byAnchor.getValue(lost).framePoint)
    }

    /** A frame ARKit isn't tracking has no camera, and its anchors no place. */
    @Test
    fun anUntrackedFrameHasNoPoses() {
        val anchor = ArAnchor(1)
        val frame = frame(
            ArTracking.EXCESSIVE_MOTION, anchors = mapOf("a" to translation(0f, 0f, -1f)))

        val ar = arFrameOf(frame, listOf(anchor to "a"))

        assertEquals(ArTracking.EXCESSIVE_MOTION, ar.tracking)
        assertNull(ar.camera)
        assertNull(ar.anchors.single().pose)
        assertNull(ar.anchors.single().framePoint)
    }

    /**
     * A depth map of the image's shape covers the frame; a 4:3 one over a 16:9 image reaches past
     * its top and bottom by a sixth each. Unknown distances read as unknown.
     */
    @Test
    fun depthCoversTheImageOrReachesPastIt() {
        val map = WorldDepth(4, 3, FloatArray(12) { 1f + it })
        val same = depthOf(map, frame(ArTracking.TRACKING, width = 1920, height = 1440))
        assertEquals(Rect(0f, 0f, 1f, 1f), same.frameBounds)
        assertEquals(12f, same[3, 2])

        val wide = depthOf(map, frame(ArTracking.TRACKING, width = 1920, height = 1080))
        assertEquals(-1f / 6f, wide.frameBounds.top, 1e-5f)
        assertEquals(7f / 6f, wide.frameBounds.bottom, 1e-5f)
        assertEquals(0f, wide.frameBounds.left)
        assertEquals(1f, wide.frameBounds.right)
        // Above the image, in the map's first row.
        assertEquals(1f, wide.at(Offset(0.1f, -0.1f)))
        assertEquals(1_000L, wide.timestampNanos)

        val holes = depthOf(
            WorldDepth(2, 1, floatArrayOf(Float.NaN, -1f)),
            frame(ArTracking.TRACKING, width = 2, height = 1))
        assertNull(holes.at(Offset(0.25f, 0.5f)))
        assertNull(holes.at(Offset(0.75f, 0.5f)))
    }

    /** A hit is as far as it is from the camera, on the surface ARKit names. */
    @Test
    fun aHitIsMeasuredFromTheCamera() {
        val hit = hitOf(
            WorldHit(translation(3f, 0f, -4f), ArSurface.VERTICAL_PLANE),
            translation(0f, 0f, 0f))
        assertEquals(5f, hit.distanceMetres, 1e-5f)
        assertEquals(ArSurface.VERTICAL_PLANE, hit.surface)
        assertEquals(3f, hit.pose.x)
    }

    /**
     * AR stops the camera's own session before ARKit takes the camera, asks ARKit for video of
     * the camera's shape, passes its frames on, and starts the camera's session again once ARKit
     * has stopped.
     */
    @Test
    fun arTakesTheCameraFromItsSessionAndGivesItBack() {
        val (opened, capabilities) = openBack()
        assertEquals(Capability.Supported(Unit), capabilities.ar)
        assertEquals(Capability.Unsupported, capabilities.arDepth)
        val control = system.sessions.single()
        val heard = HeardAr()

        val running = assertNotNull(opened.ar).start(heard)
        assertTrue(world.sessions.isEmpty(), "nothing until the queue runs")
        queue.runAll()

        assertEquals(1, control.stops)
        assertFalse(control.isRunning)
        val session = world.sessions.single()
        assertEquals(1920f / 1080f, session.aspectRatio, 1e-5f)
        assertFalse(session.depth)
        session.listener.onFrame(frame(ArTracking.TRACKING))
        assertEquals(ArTracking.TRACKING, heard.frames.single().tracking)

        running.stop()
        queue.runAll()

        assertTrue(session.stopped)
        assertEquals(2, control.starts, "the camera's session runs again")
        assertTrue(control.isRunning)
        assertEquals(0, heard.stops)
        session.listener.onFrame(frame(ArTracking.TRACKING))
        assertEquals(1, heard.frames.size, "nothing is heard once AR has stopped")
    }

    /** Depth is measured where the device can. */
    @Test
    fun depthIsAskedForWhereTheDeviceMeasuresIt() {
        world.isDepthSupported = true
        val (opened, capabilities) = openBack()
        assertEquals(Capability.Supported(Unit), capabilities.arDepth)

        assertNotNull(opened.ar).start(HeardAr())
        queue.runAll()

        assertTrue(world.sessions.single().depth)
    }

    /** AR that ARKit won't start ends at once, and the camera's own session runs again. */
    @Test
    fun arThatWontStartEndsAndTheCameraRunsAgain() {
        val (opened) = openBack()
        val control = system.sessions.single()
        world.refuseNext = true
        val heard = HeardAr()

        assertNotNull(opened.ar).start(heard)
        queue.runAll()

        assertEquals(1, heard.stops)
        assertEquals(1, control.stops)
        assertEquals(2, control.starts)
        assertTrue(control.isRunning)
    }

    /** ARKit failing ends AR, and gives the camera back. */
    @Test
    fun arkitFailingEndsAr() {
        val (opened) = openBack()
        val control = system.sessions.single()
        val heard = HeardAr()
        assertNotNull(opened.ar).start(heard)
        queue.runAll()
        val session = world.sessions.single()

        session.listener.onFailed()
        queue.runAll()

        assertEquals(1, heard.stops)
        assertTrue(session.stopped)
        assertTrue(control.isRunning)
    }

    /** A camera closed while AR runs is let go, not started again. */
    @Test
    fun aCameraClosedDuringArIsNotStartedAgain() {
        val (opened) = openBack()
        val control = system.sessions.single()
        val running = assertNotNull(opened.ar).start(HeardAr())
        queue.runAll()

        // As the session ends AR before it closes the camera.
        running.stop()
        opened.close()
        queue.runAll()

        assertTrue(world.sessions.single().stopped)
        assertEquals(1, control.starts, "the camera isn't started again")
        assertEquals(1, control.releases)
    }

    /**
     * Hit tests and anchors go to ARKit while it tracks, at the same frame point, and nowhere
     * while it doesn't; a removed anchor is let go.
     */
    @Test
    fun hitTestsAndAnchorsGoThroughArkitWhileTracking() = runBlocking {
        val (opened) = openBack()
        val heard = HeardAr()
        val running = assertNotNull(opened.ar).start(heard)
        queue.runAll()
        val session = world.sessions.single()
        session.hit = WorldHit(translation(0f, 0f, -2f), ArSurface.HORIZONTAL_PLANE)

        session.listener.onFrame(frame(ArTracking.INITIALIZING))
        assertNull(running.hitTest(Offset(0.25f, 0.75f)))
        assertNull(running.addAnchor(ArPose(0f, 0f, -1f, 0f, 0f, 0f, 1f)))
        assertTrue(session.raycasts.isEmpty())

        session.listener.onFrame(frame(ArTracking.TRACKING))
        val hit = assertNotNull(running.hitTest(Offset(0.25f, 0.75f)))
        assertEquals(listOf(0.25f to 0.75f), session.raycasts)
        assertEquals(2f, hit.distanceMetres, 1e-5f)
        assertEquals(ArSurface.HORIZONTAL_PLANE, hit.surface)
        val anchor = assertNotNull(running.addAnchor(hit.pose))
        val name = session.anchors.keys.single()
        assertEquals(-2f, session.anchors.getValue(name)[14])

        session.listener.onFrame(
            frame(ArTracking.TRACKING, anchors = mapOf(name to translation(0f, 0f, -2f))))
        val tracked = heard.frames.last().anchors.single()
        assertEquals(anchor, tracked.anchor)
        assertClose(Offset(0.5f, 0.5f), tracked.framePoint)

        running.removeAnchor(anchor)
        assertTrue(session.anchors.isEmpty())
    }

    /** Opens the back camera and returns it with its capabilities. */
    private fun openBack(): Pair<OpenedCamera, CameraCapabilities> {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.first { it.id == CameraId("triple") }, null, callback)
        queue.runAll()
        return assertNotNull(callback.opened) to assertNotNull(callback.capabilities)
    }

    /** A frame of a [width] x [height] image at fx = fy = 1000 about its middle, at 1000 ns. */
    private fun frame(
        tracking: ArTracking,
        camera: FloatArray = translation(0f, 0f, 0f),
        anchors: Map<String, FloatArray> = emptyMap(),
        width: Int = 1920,
        height: Int = 1080,
    ) = WorldFrame(
        timestampNanos = 1_000L,
        tracking = tracking,
        cameraTransform = camera,
        intrinsics = floatArrayOf(1000f, 1000f, width / 2f, height / 2f),
        imageWidth = width,
        imageHeight = height,
        anchors = anchors,
        depth = null,
        image = null,
    )

    /** An unturned transform to ([x], [y], [z]), column-major. */
    private fun translation(x: Float, y: Float, z: Float) = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        x, y, z, 1f,
    )

    private fun assertClose(expected: Offset, actual: Offset?) {
        val point = assertNotNull(actual)
        assertTrue(
            abs(expected.x - point.x) < 1e-4f && abs(expected.y - point.y) < 1e-4f,
            "expected $expected, was $point")
    }

    /** What AR told its listener. */
    private class HeardAr : ArListener {
        /** Every frame, in order. */
        val frames = mutableListOf<ArFrame>()

        /** How many times AR said it stopped. */
        var stops = 0

        override fun onFrame(frame: ArFrame) {
            frames += frame
        }

        override fun onStopped() {
            stops++
        }
    }
}
