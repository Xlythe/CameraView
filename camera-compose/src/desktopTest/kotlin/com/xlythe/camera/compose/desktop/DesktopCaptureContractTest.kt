package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.FlashMode
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.Mp4Info
import com.xlythe.camera.compose.PictureExtras
import com.xlythe.camera.compose.PictureOptions
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.CaptureContract
import com.xlythe.camera.compose.CaptureScene
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.isEndOfStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared capture contract on the desktop: the provider's own open of a GStreamer test
 * pattern as the camera, the session's own commands, and GStreamer's encoders and muxer, with a
 * test tone in place of the microphone, so no test opens a camera or a microphone.
 */
class DesktopCaptureContractTest : CaptureContract() {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    /**
     * A motion photo's clip from GStreamer's test pattern: about three seconds, the still about a
     * second and a half in, each frame decoding, and the picture done soon after its clip.
     */
    @Test
    fun aMotionPhotosClipIsThreeSecondsAroundItsStill() = withCamera {
        assertEquals(Capability.Supported(Unit), capabilities.motionPhoto)
        session.setMotionPhoto(true)
        stream(2_000)
        val path = file("motion.jpg")
        val started = System.nanoTime()
        session.takePicture(MediaDestination.File(path), PictureOptions(flash = FlashMode.OFF))
        val tookMillis = (System.nanoTime() - started) / 1_000_000
        val clip = assertNotNull(PictureExtras.read(File(path).readBytes()).clip)
        val movie = File(file("clip.mp4")).apply { writeBytes(clip.mp4) }
        val info = assertNotNull(Mp4Info.read(movie.path))
        val decoded = decodedFrames(movie.path)
        println("DESKTOP motion photo (${runtime.platform.os}): clip ${info.durationUs} µs, " +
            "${info.video?.sampleCount} frames, $decoded decoded, still at ${clip.presentationUs} µs, " +
            "picture took $tookMillis ms")
        assertTrue(info.durationUs in 2_600_000L..3_400_000L, "${info.durationUs} µs")
        assertTrue(clip.presentationUs in 1_200_000L..1_800_000L, "still at ${clip.presentationUs} µs")
        assertEquals(info.video?.sampleCount, decoded.toLong(), "every frame decodes")
        assertTrue(tookMillis < 6_000, "$tookMillis ms")
    }

    /** How many frames of the movie at [path] GStreamer decodes. */
    private fun decodedFrames(path: String): Int {
        val pipeline = runtime.pipeline(
            "filesrc name=src ! decodebin ! videoconvert ! video/x-raw,format=BGRA ! appsink name=video sync=false")
        try {
            pipeline.set("src", "location", path)
            check(pipeline.play()) { "Can't play $path" }
            val sink = pipeline.appSink("video")
            var frames = 0
            val deadline = System.nanoTime() + 20_000_000_000L
            while (true) {
                check(System.nanoTime() < deadline) { "$path didn't end" }
                val sample = sink.pull(100_000_000L)
                if (sample == null) {
                    if (runtime.isEndOfStream(pipeline, "video")) return frames
                    continue
                }
                sample.close()
                frames++
            }
        } finally {
            pipeline.close()
        }
    }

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
