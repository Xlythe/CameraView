package com.xlythe.camera.compose

import kotlin.test.Test
import kotlin.test.assertEquals

/** AR on iOS as the simulator, which has no world tracking, reports it. */
class IosArTest {
    /** A back camera's capabilities before AR is weighed. */
    private val back = CameraCapabilities(
        photo = Capability.Supported(Unit),
        video = Capability.Supported(Unit),
        audio = Capability.Supported(Unit),
        zoomRatio = Capability.Unsupported,
        exposureCompensation = Capability.Unsupported,
    )

    @Test
    fun theSimulatorCantTrackTheWorld() {
        val ar = back.withArOf(CameraFacing.BACK)
        assertEquals(Capability.Unsupported, ar.ar)
        assertEquals(Capability.Unsupported, ar.arDepth)
    }

    @Test
    fun aFrontCameraNeverRunsAr() {
        assertEquals(Capability.Unsupported, back.withArOf(CameraFacing.FRONT).ar)
    }
}
