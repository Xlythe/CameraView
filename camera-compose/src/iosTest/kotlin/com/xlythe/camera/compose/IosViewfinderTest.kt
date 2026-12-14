@file:OptIn(ExperimentalTestApi::class)

package com.xlythe.camera.compose

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The shared viewfinder over this simulator's real AVFoundation, which has no camera: it lists
 * none, an open fails, for the permission a test process lacks or as not found, and the
 * viewfinder shows nothing and maps nothing.
 */
class IosViewfinderTest : PlatformTest() {
    @Test
    fun aViewfinderWithNoCameraShowsNothing() = runComposeUiTest {
        val provider = IosCameraProvider(AvfCaptureSystem, dispatchQueue("test"), mainQueue)
        var session: CameraSession? = null
        var opened: CameraSessionState? = null
        var scope: ViewfinderScope? = null
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val remembered = rememberCameraSession()
                SideEffect { session = remembered }
                LaunchedEffect(Unit) { opened = remembered.open(CameraId("0")) }
                Viewfinder(remembered, Modifier.requiredSize(300.dp, 400.dp)) {
                    SideEffect { scope = this }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { opened != null }

        assertEquals(emptyList(), assertNotNull(session).cameras.value)
        val status = permissionStatusOf(AvfCaptureSystem.authorizationStatus(Permission.CAMERA))
        assertEquals(
            if (status == PermissionStatus.GRANTED) {
                CameraFailure.NotFound
            } else {
                CameraFailure.PermissionDenied(status)
            },
            assertIs<CameraSessionState.Failed>(opened).failure)
        assertNull(assertNotNull(session).preview.value)
        assertNull(assertNotNull(scope).toFrame(Offset(10f, 10f)))
    }
}
