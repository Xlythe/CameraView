@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import org.jetbrains.skia.Image
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.loadTracksWithMediaType
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The shared capture contract on iOS's test cameras, as an app's tests get them from TestCameras
 * on a simulator: the back test camera, its pictures encoded by Skia and its recordings by
 * AVFoundation's writer.
 */
class IosTestCamerasTest : CaptureContract() {
    /**
     * Each camera's pictures decode at its size, and a recording paused for half a second of two
     * holds the second and a half recorded, every frame of it decoding.
     */
    @Test
    fun bothCamerasPicturesDecodeAndTheirRecordingsPlay() = withCamera {
        for (camera in session.cameras.value) {
            assertIs<CameraSessionState.Open>(session.open(camera.id))
            stream(300)
            for (format in listOf(PictureFormat.JPEG, PictureFormat.PNG)) {
                val path = file("${camera.id.value}.${format.mimeType.extension}")
                session.setPictureFormat(format)
                session.takePicture(MediaDestination.File(path))
                val image = Image.makeFromEncoded(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
                assertEquals(640 to 480, image.width to image.height, path)
                image.close()
            }

            val movie = file("${camera.id.value}.mov")
            val recording = session.startRecording(
                MediaDestination.File(movie), RecordingOptions(audio = false))
            stream(1_000)
            recording.pause()
            stream(500)
            recording.resume()
            stream(500)
            recording.stop()
            val frames = decodedFrames(movie)
            val span = frames.last().first - frames.first().first
            println("IOS test camera ${camera.facing}: ${frames.size} frames over ${span / 1_000} us")
            assertTrue(frames.all { it.second == 640 to 480 }, "every frame 640x480")
            assertTrue(span in 1_200_000_000L..1_900_000_000L, "$span ns")
            assertTrue(frames.size in 35..50, "${frames.size} frames")
        }
    }

    override fun withCamera(test: suspend CaptureScene.() -> Unit) = runBlocking {
        val folder = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "test-cameras-${NSUUID().UUIDString}"
        FileSystem.SYSTEM.createDirectories(folder)
        val provider = SyntheticCameraProvider(IosSyntheticMedia, library = null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            provider.close()
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }

    /**
     * Each frame of the movie at [path] that AVFoundation decodes: its presentation time, in
     * nanoseconds, and its size.
     */
    private fun decodedFrames(path: String): List<Pair<Long, Pair<Int, Int>>> {
        val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path), null)
        var tracks: List<AVAssetTrack> = emptyList()
        val loaded = dispatch_semaphore_create(0)
        asset.loadTracksWithMediaType(AVMediaTypeVideo!!) { found, _ ->
            tracks = found.orEmpty().filterIsInstance<AVAssetTrack>()
            dispatch_semaphore_signal(loaded)
        }
        dispatch_semaphore_wait(loaded, DISPATCH_TIME_FOREVER)
        val reader = AVAssetReader.assetReaderWithAsset(asset, null)!!
        val output = AVAssetReaderTrackOutput.assetReaderTrackOutputWithTrack(
            tracks.single(),
            mapOf<Any?, Any?>(
                CFBridgingRelease(CFRetain(kCVPixelBufferPixelFormatTypeKey)) as String to
                    NSNumber(unsignedInt = kCVPixelFormatType_32BGRA)))
        reader.addOutput(output)
        check(reader.startReading()) { "AVAssetReader can't read $path" }
        val frames = mutableListOf<Pair<Long, Pair<Int, Int>>>()
        while (true) {
            val buffer = output.copyNextSampleBuffer() ?: break
            val pixels = CMSampleBufferGetImageBuffer(buffer)!!
            val at = CMSampleBufferGetPresentationTimeStamp(buffer).useContents {
                value * 1_000_000_000L / timescale
            }
            frames += at to (CVPixelBufferGetWidth(pixels).toInt() to CVPixelBufferGetHeight(pixels).toInt())
            CFRelease(buffer)
        }
        return frames
    }
}
