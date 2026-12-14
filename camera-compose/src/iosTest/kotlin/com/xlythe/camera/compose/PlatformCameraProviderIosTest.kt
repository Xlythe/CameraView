@file:OptIn(ExperimentalTestApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [rememberCameraSession] with no provider given, as an app calls it: the session runs on this
 * simulator's real AVFoundation, which has no camera.
 */
class PlatformCameraProviderIosTest : PlatformTest() {
    @Test
    fun aRememberedSessionRunsOnAvFoundation() = runComposeUiTest {
        var session: CameraSession? = null
        var opened: CameraSessionState? = null
        setContent {
            val remembered = rememberCameraSession()
            SideEffect { session = remembered }
            LaunchedEffect(Unit) { opened = remembered.open(CameraId("0")) }
        }
        waitUntil(timeoutMillis = 5_000) { opened != null }

        val provider = assertIs<IosCameraProvider>(assertNotNull(session).provider)
        assertEquals(camerasOf(AvfCaptureSystem.devices()).map { it.info }, provider.cameras.value)
        // The open fails as AVFoundation answers it: for the permission a test process lacks, or
        // as not found where it has it.
        val status = permissionStatusOf(AvfCaptureSystem.authorizationStatus(Permission.CAMERA))
        assertEquals(
            if (status == PermissionStatus.GRANTED) {
                CameraFailure.NotFound
            } else {
                CameraFailure.PermissionDenied(status)
            },
            assertIs<CameraSessionState.Failed>(opened).failure)
    }

    @Test
    fun theSessionAndItsProviderLastThroughRecompositions() = runComposeUiTest {
        val sessions = mutableListOf<CameraSession>()
        var round by mutableStateOf(0)
        setContent {
            // Read, so each round recomposes the call.
            round.let { }
            val remembered = rememberCameraSession()
            SideEffect { sessions += remembered }
        }
        waitForIdle()
        round++
        waitForIdle()

        assertTrue(sessions.size >= 2, "Composed ${sessions.size} times")
        assertSame(sessions.first(), sessions.last())
        assertIs<IosCameraProvider>(sessions.last().provider)
    }
}
