package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** ISO, exposure time, focus distance and colour temperature through the session. */
@OptIn(ExperimentalCoroutinesApi::class)
class ManualControlTest {
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(provider, backgroundScope).also { runCurrent() }

    /** Opens [camera] with [control], able to do [capabilities], and returns its open. */
    private fun TestScope.openWith(
        session: CameraSession,
        provider: FakeCameraProvider,
        control: CameraControl?,
        capabilities: CameraCapabilities = MANUAL,
        camera: CameraInfo = BACK,
    ): FakeOpen {
        val result = async { session.open(camera.id) }
        runCurrent()
        val open = provider.opens.last()
        open.succeed(capabilities = capabilities, control = control)
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
        return open
    }

    /** The failure [block] threw. */
    private suspend fun failureOf(block: suspend () -> Unit): ControlFailure =
        assertFailsWith<ControlException> { block() }.failure

    @Test
    fun eachManualSetterReachesTheCameraAndShowsInTheControls() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)

        assertEquals(400f, session.setIso(400f))
        assertEquals(0.01f, session.setExposureTime(0.01f))
        assertEquals(2f, session.setFocusDistance(2f))
        assertEquals(5500f, session.setColorTemperature(5500f))

        assertEquals(
            listOf(
                "manual exposure 400.0 null", "manual exposure 400.0 0.01",
                "focus distance 2.0", "white balance 5500.0"),
            control.calls)
        assertEquals(
            CameraControls(
                iso = 400f, exposureTime = 0.01f, focusDistance = 2f, colorTemperature = 5500f),
            session.controls.value)
    }

    @Test
    fun eachIsHeldToTheCamerasRange() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        openWith(session, provider, FakeCameraControl())

        assertEquals(3200f, session.setIso(10_000f))
        assertEquals(400f, session.setIso(400.4f), "in whole steps")
        assertEquals(0.5f, session.setExposureTime(4f))
        assertEquals(0f, session.setFocusDistance(-1f))
        assertEquals(2000f, session.setColorTemperature(1000f))
        assertEquals(8000f, session.setColorTemperature(20_000f))
    }

    @Test
    fun nullLetsTheCameraChooseAgain() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)
        session.setIso(400f)
        session.setExposureTime(0.01f)
        session.setFocusDistance(2f)
        session.setColorTemperature(5500f)

        assertEquals(null, session.setIso(null))
        assertEquals(null, session.setExposureTime(null))
        assertEquals(null, session.setFocusDistance(null))
        assertEquals(null, session.setColorTemperature(null))

        assertEquals(
            listOf(
                "manual exposure null 0.01", "manual exposure null null",
                "focus distance null", "white balance null"),
            control.calls.drop(4))
        assertEquals(CameraControls(), session.controls.value)
    }

    @Test
    fun whatTheCameraDerivesShowsInTheControls() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        // A camera that holds exposure only as a pair, choosing the ISO that keeps the metered
        // brightness.
        val control = FakeCameraControl().apply {
            exposesAs = { ManualExposure(it.iso ?: 800f, it.exposureTime) }
        }
        openWith(session, provider, control)

        assertEquals(0.01f, session.setExposureTime(0.01f))

        assertEquals(CameraControls(iso = 800f, exposureTime = 0.01f), session.controls.value)
    }

    @Test
    fun eachIsRefusedAsItsCapabilitySays() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(
            session, provider, control,
            PHONE_CAPABILITIES.copy(
                iso = Capability.Unsupported,
                exposureTime = Capability.Unavailable(UnavailableReason.Combination),
                colorTemperature = Capability.Unsupported))

        assertEquals(ControlFailure.Unsupported, failureOf { session.setIso(100f) })
        assertEquals(
            ControlFailure.Unavailable(UnavailableReason.Combination),
            failureOf { session.setExposureTime(0.01f) })
        assertEquals(ControlFailure.NotImplemented, failureOf { session.setFocusDistance(1f) })
        assertEquals(ControlFailure.Unsupported, failureOf { session.setColorTemperature(5000f) })

        assertEquals(emptyList(), control.calls)
    }

    @Test
    fun aValueThatIsntOneIsRefusedBeforeTheCamera() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val control = FakeCameraControl()
        openWith(session, provider, control)

        for (iso in listOf(0f, -100f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { session.setIso(iso) }
        }
        for (seconds in listOf(0f, -1f, Float.NaN)) {
            assertFailsWith<IllegalArgumentException> { session.setExposureTime(seconds) }
        }
        assertFailsWith<IllegalArgumentException> { session.setFocusDistance(Float.NaN) }
        assertFailsWith<IllegalArgumentException> { session.setColorTemperature(0f) }

        assertEquals(emptyList(), control.calls)
    }

    @Test
    fun theControlsAreRefittedWhenTheRangesChangeAndResetForANewCamera() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val open = openWith(session, provider, FakeCameraControl())
        session.setIso(3200f)
        session.setColorTemperature(8000f)

        open.callback.onCapabilitiesChanged(
            MANUAL.copy(
                iso = Capability.Supported(SupportedRange(50f..1600f, 1f)),
                colorTemperature = Capability.Supported(SupportedRange(3000f..6500f, 1f))))
        runCurrent()
        assertEquals(1600f, session.controls.value.iso)
        assertEquals(6500f, session.controls.value.colorTemperature)

        openWith(session, provider, FakeCameraControl(), camera = FRONT)
        assertEquals(CameraControls(), session.controls.value)
    }

    companion object {
        /** A phone's back camera with every manual control. */
        val MANUAL = PHONE_CAPABILITIES.copy(
            iso = Capability.Supported(SupportedRange(32f..3200f, 1f)),
            exposureTime = Capability.Supported(SupportedRange(0.0001f..0.5f, 0f)),
            focusDistance = Capability.Supported(
                FocusDistances(SupportedRange(0f..10f, 0f), calibrated = true)),
            colorTemperature = Capability.Supported(SupportedRange(2000f..8000f, 1f)),
        )
    }
}
