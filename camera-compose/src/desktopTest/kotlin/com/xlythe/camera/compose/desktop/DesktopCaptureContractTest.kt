package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.CaptureContract
import com.xlythe.camera.compose.CaptureScene
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.MediaRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import java.nio.file.Files
import kotlin.test.assertIs

/**
 * The shared capture contract on the desktop: the provider's own open of a GStreamer test
 * pattern as the camera, the session's own commands, and GStreamer's encoders and muxer, with a
 * test tone in place of the microphone, so no test opens a camera or a microphone.
 */
class DesktopCaptureContractTest : CaptureContract() {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    override fun withCamera(test: suspend CaptureScene.() -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("contract")
        val os = runtime.platform.os
        val record = TestPatternDevices.record(
            os, 1, TestPatternDevices.rawCaps(640 to 480, format = "BGRA"),
            facing = CameraFacing.FRONT)
        val devices =
            TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true pattern=ball"))
        val io = MediaIo(temporaryDirectory = folder.toOkioPath())
        val provider = DesktopCameraProvider(
            GrantedSystem(os), devices, GstStreamFactory(runtime, devices),
            captures = { preview -> DesktopCameraCapture(runtime, preview, { TONE }, io) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cameraSession = CameraSession(provider, scope, io = io)
        try {
            val open = assertIs<CameraSessionState.Open>(
                cameraSession.open(provider.cameras.value.single().id))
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

    private companion object {
        /** The sound in place of a microphone's. */
        val TONE = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")
    }
}
