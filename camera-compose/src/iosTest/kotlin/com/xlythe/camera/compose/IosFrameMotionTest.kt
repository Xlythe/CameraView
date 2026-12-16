package com.xlythe.camera.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosFrameMotionTest {
    @Test
    fun theMotionComesInTheBackCamerasAxesWhileFramesAreAnalyzed() {
        val sensors = FakeMotion()
        val seen = mutableListOf<MotionSample>()
        val started = frames(sensors, front = false).start(
            FrameOptions(format = FrameFormat.BGRA_8888, motion = true), sink(seen))

        // An upright phone reads gravity up its y; the back camera's rows run down the screen.
        sensors.reading(MotionType.ACCELERATION, 7, 0f, 9.8f, 0f)
        started.close()
        sensors.reading(MotionType.ACCELERATION, 8, 0f, 9.8f, 0f)

        val sample = seen.single()
        assertEquals(MotionType.ACCELERATION, sample.type)
        assertEquals(7L, sample.timestampNanos)
        assertEquals(Triple(-9.8f, 0f, 0f), Triple(sample.x, sample.y, sample.z))
        assertTrue(sensors.closed)
    }

    @Test
    fun theFrontCameraLooksOutOfTheScreen() {
        val sensors = FakeMotion()
        val seen = mutableListOf<MotionSample>()
        frames(sensors, front = true).start(
            FrameOptions(format = FrameFormat.BGRA_8888, motion = true), sink(seen)).use {
            // Lying face up, the phone reads gravity out of its screen.
            sensors.reading(MotionType.ACCELERATION, 1, 0f, 0f, 9.8f)
        }

        assertEquals(9.8f, seen.single().z)
    }

    @Test
    fun theSensorsStayOffUnlessTheAnalyzerAsks() {
        val sensors = FakeMotion()
        frames(sensors, front = false).start(
            FrameOptions(format = FrameFormat.BGRA_8888), sink(mutableListOf())).close()

        assertNull(sensors.onReading)
        assertFalse(sensors.closed)
    }

    private fun frames(sensors: DeviceMotion, front: Boolean) = IosFrames(
        SerialQueue { it() }, { StillOutput() }, { front },
        object : InterfaceOrientation {
            override val value = INTERFACE_PORTRAIT

            override fun follow() = AutoCloseable {}
        }, sensors)

    private fun sink(seen: MutableList<MotionSample>) = object : FrameSink {
        override fun onFrame(frame: CameraFrame) {}

        override fun onMotion(sample: MotionSample) {
            seen += sample
        }
    }
}

/** Motion sensors whose readings the test hands over itself. */
private class FakeMotion : DeviceMotion {
    /** Hears the readings, once started. */
    var onReading: ((MotionType, Long, Float, Float, Float) -> Unit)? = null

    /** Whether the readings were stopped. */
    var closed = false

    override fun start(
        onReading: (MotionType, Long, Float, Float, Float) -> Unit,
    ): AutoCloseable {
        this.onReading = onReading
        return AutoCloseable { closed = true }
    }

    /** Hands a reading over, in the device's axes. */
    fun reading(type: MotionType, nanos: Long, x: Float, y: Float, z: Float) {
        onReading?.invoke(type, nanos, x, y, z)
    }
}

/** An output that takes the analysis but hands no frames over. */
private class StillOutput : FrameOutput {
    override fun start(pixelFormat: UInt, listener: FrameListener): Boolean = true

    override fun stop() {}
}
