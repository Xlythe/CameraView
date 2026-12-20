package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.WebCameraProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The shared capture contract on a browser camera: the browser's own fake camera and microphone,
 * on the shared session, in each browser Karma runs.
 */
class WebCaptureContractTest : CaptureContract() {
    override fun withCamera(test: suspend CaptureScene.() -> Unit): TestResult = runTest(timeout = 180.seconds) {
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider = WebCameraProvider(scope)
            val cameraSession = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            val folder = "/capture-contract-${++runs}"
            platformFileSystem.createDirectories(folder.toPath())
            try {
                assertEquals(PermissionStatus.GRANTED, cameraSession.requestPermission(Permission.CAMERA))
                assertEquals(PermissionStatus.GRANTED, cameraSession.requestPermission(Permission.MICROPHONE))
                val cameras = cameraSession.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
                val open = assertIs<CameraSessionState.Open>(cameraSession.open(cameras.first().id))
                object : CaptureScene {
                    override val session = cameraSession
                    override val capabilities = open.capabilities
                    override fun file(name: String): String = "$folder/$name"
                    override suspend fun stream(millis: Long) = delay(millis)
                }.test()
            } finally {
                cameraSession.close()
                scope.cancel()
                platformFileSystem.deleteRecursively(folder.toPath())
            }
        }
    }

    private companion object {
        /** How many cameras the tests have opened, so each has a folder of its own. */
        var runs = 0
    }
}
