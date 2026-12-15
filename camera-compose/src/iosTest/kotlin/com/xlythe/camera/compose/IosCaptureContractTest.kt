@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import com.xlythe.camera.compose.Devices.wide
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.Foundation.NSUUID
import kotlin.concurrent.Volatile
import kotlin.test.assertIs

/**
 * The shared capture contract on iOS: the provider's own open, the session's own commands, a
 * stand-in photo pipeline that encodes with ImageIO, and AVFoundation's real writer recording
 * synthetic frames and sound, made live on the host clock as a camera and a microphone make them.
 */
class IosCaptureContractTest : CaptureContract() {
    override fun withCamera(test: suspend CaptureScene.() -> Unit) = runBlocking {
        val folder = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "contract-${NSUUID().UUIDString}"
        FileSystem.SYSTEM.createDirectories(folder)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val camera = SyntheticCamera(scope)
        val provider = IosCameraProvider(
            FakeCaptureSystem(listOf(wide)),
            queue = { it() },
            main = { it() },
            library = null,
            newCapture = { _, view ->
                IosCameraCapture(
                    FakePhotoOutput(), camera::outputs, view, hasMicrophone = true,
                    io = MediaIo(temporaryDirectory = folder))
            },
        ).also { it.watch() }
        val cameraSession =
            CameraSession(provider, scope, io = MediaIo(temporaryDirectory = folder))
        try {
            val open = assertIs<CameraSessionState.Open>(
                cameraSession.open(provider.cameras.value.first().id))
            object : CaptureScene {
                override val session = cameraSession
                override val capabilities = open.capabilities
                override fun file(name: String): String = (folder / name).toString()
                override suspend fun stream(millis: Long) = delay(millis)
            }.test()
        } finally {
            cameraSession.close()
            scope.cancel()
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }

    /**
     * A camera and a microphone that make frames and sound live once a recording takes them:
     * 30 frames a second, and sound every 20 ms, stamped on the host clock as AVFoundation
     * stamps a camera's.
     */
    private class SyntheticCamera(
        /** Where they're made. */
        private val scope: CoroutineScope,
    ) {
        /** A recording's outputs, with sound where [audio] says. */
        fun outputs(audio: Boolean): RecordingOutputs = Outputs(audio)

        /** One recording's outputs. */
        private inner class Outputs(
            /** Whether there's sound. */
            audio: Boolean,
        ) : RecordingOutputs {
            /** Where buffers go now. */
            @Volatile
            private var sink: SampleSink? = null

            override val audioFormat: AudioTrackFormat? =
                if (audio) AudioTrackFormat(RATE, 1) else null

            /** Makes frames. */
            private val frames: Job = scope.launch { makeFrames() }

            /** Makes sound, where there's any. */
            private val sound: Job? = if (audio) scope.launch { makeSound() } else null

            override fun lock(orientation: CaptureOrientation) = Unit

            override fun send(sink: SampleSink?) {
                this.sink = sink
            }

            override fun close() {
                sink = null
                frames.cancel()
                sound?.cancel()
            }

            /** A frame every 30th of a second, on its own grid from the first. */
            private suspend fun CoroutineScope.makeFrames() {
                val start = HostClock.nowNanos()
                var index = 0L
                while (isActive) {
                    val pts = start + index * FRAME_NANOS
                    val wait = pts - HostClock.nowNanos()
                    if (wait > 0) delay(wait / 1_000_000 + 1)
                    sink?.let { target ->
                        SampleBuffer.adopt(syntheticVideoBuffer(WIDTH, HEIGHT, GREY, pts, FRAME_NANOS))
                            .use { target.video(it) }
                    }
                    index++
                }
            }

            /** 20 ms of a tone at a time, each where the last ended. */
            private suspend fun CoroutineScope.makeSound() {
                val start = HostClock.nowNanos()
                var made = 0L
                while (isActive) {
                    val pts = start + made * 1_000_000_000L / RATE
                    val wait = pts - HostClock.nowNanos()
                    if (wait > 0) delay(wait / 1_000_000 + 1)
                    val samples = ShortArray(CHUNK) { (it % 48 * 400 - 9_600).toShort() }
                    sink?.let { target ->
                        SampleBuffer.adopt(syntheticAudioBuffer(samples, RATE, 1, pts))
                            .use { target.audio(it) }
                    }
                    made += CHUNK
                }
            }
        }
    }

    private companion object {
        /** The frames' width. */
        const val WIDTH = 320

        /** The frames' height. */
        const val HEIGHT = 240

        /** The frames' colour. */
        const val GREY = 0xFF808080.toInt()

        /** A frame's length. */
        const val FRAME_NANOS = 1_000_000_000L / 30

        /** The sound's sample rate. */
        const val RATE = 48_000

        /** Samples a sound buffer holds: 20 ms. */
        const val CHUNK = 960
    }
}
