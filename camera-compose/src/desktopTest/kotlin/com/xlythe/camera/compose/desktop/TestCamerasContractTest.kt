package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.CaptureContract
import com.xlythe.camera.compose.CaptureScene
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The shared capture contract on the desktop's test cameras, as an app's tests get them from
 * TestCameras: the back test camera, opened, streamed, captured and recorded by the same
 * provider and pipelines as a webcam.
 */
class TestCamerasContractTest : CaptureContract() {
    /** A back and a front camera, which need no permission and have no microphone. */
    @Test
    fun aBackAndAFrontCameraThatNeedNothing() = withCamera {
        assertEquals(Capability.Unsupported, capabilities.audio)
        assertEquals(
            listOf(CameraFacing.BACK, CameraFacing.FRONT), session.cameras.value.map { it.facing })
        for (permission in Permission.entries) {
            assertEquals(PermissionStatus.GRANTED, session.requestPermission(permission))
        }
    }

    override fun withCamera(test: suspend CaptureScene.() -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("contract")
        val provider = TestPatternCameras.create() as DesktopCameraProvider
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cameraSession =
            CameraSession(provider, scope, io = MediaIo(temporaryDirectory = folder.toOkioPath()))
        try {
            val open = assertIs<CameraSessionState.Open>(
                cameraSession.open(provider.cameras.value.first().id))
            object : CaptureScene {
                override val session = cameraSession
                override val capabilities = open.capabilities
                override fun file(name: String): String = folder.resolve(name).toString()
                override suspend fun stream(millis: Long) = delay(millis)
            }.test()
        } finally {
            cameraSession.close()
            scope.cancel()
            provider.close()
            folder.toFile().deleteRecursively()
        }
    }
}
