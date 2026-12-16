package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FrameMotionTest {
    @Test
    fun eachFrameCarriesTheMotionSinceTheLastUpToItsOwnTime() {
        val seen = mutableListOf<List<Long>>()
        val gate = FrameGate({ frame -> seen += frame.motion.map { it.timestampNanos } },
            CompletableDeferred())
        gate.onMotion(gyro(5))
        gate.onMotion(gyro(10))
        gate.onFrame(fakeFrame(10))
        gate.onMotion(gyro(15))
        gate.onMotion(gyro(25))
        gate.onFrame(fakeFrame(20))
        gate.onFrame(fakeFrame(30))

        assertEquals(listOf(listOf(5L, 10L), listOf(15L), listOf(25L)), seen)
    }

    @Test
    fun aStalledAnalyzerLosesOnlyTheOldestMotion() {
        val buffer = MotionBuffer(capacity = 3)
        for (time in 1L..5L) buffer.add(gyro(time))

        assertEquals(listOf(3L, 4L), buffer.takeUntil(4).map { it.timestampNanos })
        assertEquals(listOf(5L), buffer.takeUntil(Long.MAX_VALUE).map { it.timestampNanos })
        assertTrue(buffer.takeUntil(Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun theMotionIsInTheAxesOfTheFramesPixels() {
        // A frame a platform turned a quarter clockwise from the sensor's pixels: the sensor's x
        // runs down the frame and its y right to left.
        val turned = gyro(1, x = 1f, y = 2f, z = 3f).inFrame(turn = 90, mirrored = false)
        assertEquals(Triple(-2f, 1f, 3f), Triple(turned.x, turned.y, turned.z))

        // Mirrored, a push stays a push but a turn goes the other way.
        val pushed = MotionSample(MotionType.ACCELERATION, 1, 1f, 2f, 3f).inFrame(0, true)
        assertEquals(Triple(-1f, 2f, 3f), Triple(pushed.x, pushed.y, pushed.z))
        val spun = gyro(1, x = 1f, y = 2f, z = 3f).inFrame(0, mirrored = true)
        assertEquals(Triple(1f, -2f, -3f), Triple(spun.x, spun.y, spun.z))
    }

    @Test
    fun aPortraitPhonesBackCameraSeesGravityAlongItsRows() {
        // A back camera mounted, as most are, a quarter turn from upright: its rows run down the
        // portrait screen, so an upright phone's reading of gravity, up its y, lies along -x.
        val axes = cameraAxes(sensorTurn = 90, front = false)
        val upright = motionSampleOf(MotionType.ACCELERATION, 1, 0f, 9.8f, 0f, axes)
        assertEquals(Triple(-9.8f, 0f, 0f), Triple(upright.x, upright.y, upright.z))

        // Facing the user, it looks the other way, so its depth runs out of the screen.
        val front = cameraAxes(sensorTurn = 90, front = true)
        val lying = motionSampleOf(MotionType.ACCELERATION, 1, 0f, 0f, 9.8f, front)
        assertEquals(9.8f, lying.z)
    }

    @Test
    fun aFrameTurnedByThePlatformGetsItsMotionTurnedToo() {
        var motion = emptyList<MotionSample>()
        val gate = FrameGate({ motion = it.motion }, CompletableDeferred())
        gate.onMotion(gyro(1, x = 1f, y = 2f, z = 3f))
        gate.onFrame(CameraFrame(
            1, 1, FrameFormat.BGRA_8888,
            listOf(FramePlane(4, 4, ArrayPlaneData(byteArrayOf(1, 2, 3, -1)))),
            rotationDegrees = 0, mirrored = false, timestampNanos = 2, sensorTurn = 90))

        assertEquals(Triple(-2f, 1f, 3f), motion.single().let { Triple(it.x, it.y, it.z) })
    }

    private fun gyro(time: Long, x: Float = 0f, y: Float = 0f, z: Float = 0f) =
        MotionSample(MotionType.ROTATION_RATE, time, x, y, z)
}
