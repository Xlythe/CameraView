@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.loadTracksWithMediaType
import platform.AVFoundation.naturalSize
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * iOS's own side of the shared commands: what the viewfinder shows reaching the photo pipeline
 * and the writer, the shared quality's sizes, and the flash on a camera without one.
 */
class IosCameraCaptureTest {
    /** A folder of the test's own. */
    private val folder = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "capture-${NSUUID().UUIDString}")
        .also { FileSystem.SYSTEM.createDirectories(it) }

    @AfterTest
    fun tearDown() = FileSystem.SYSTEM.deleteRecursively(folder)

    /** A picture is turned and mirrored as the preview is, and cut to what it shows. */
    @Test
    fun aPictureStandsAndIsCutAsTheViewfinderShows() = runBlocking {
        val photos = FakePhotoOutput(width = 64, height = 48)
        val turned = CaptureOrientation(3, true)
        val capture = capture(photos, CaptureView(turned, Rect(0.25f, 0.25f, 0.75f, 0.75f), 0, true))
        val path = (folder / "cut.jpg").toString()

        val orientation = capture.takePicture(path, PictureOptions(flash = FlashMode.OFF))

        assertEquals(turned, photos.requests.single().orientation)
        val image = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
        assertEquals(32 to 24, image.width to image.height, "the middle quarter")
        // Landscape on a back camera's sensor, mirrored: EXIF's mirrored-only tag.
        assertEquals(MediaOrientation.FLIP_HORIZONTAL, orientation)
    }

    /** A picture larger than its quality's lines shrinks to them, keeping its shape. */
    @Test
    fun aPictureShrinksToItsQuality() = runBlocking {
        val capture = capture(FakePhotoOutput(width = 1600, height = 1200), upright())
        for ((quality, size) in listOf(
            CaptureQuality.LOW to (640 to 480),
            CaptureQuality.MEDIUM to (960 to 720),
            CaptureQuality.HIGH to (1440 to 1080),
            CaptureQuality.MAX to (1600 to 1200),
        )) {
            val path = (folder / "$quality.jpg").toString()
            capture.takePicture(path, PictureOptions(flash = FlashMode.OFF, quality = quality))
            val image = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
            assertEquals(size, image.width to image.height, "$quality")
        }
    }

    /** Automatic flash on a camera without one takes the picture without it. */
    @Test
    fun automaticFlashWithoutAFlashTakesThePictureWithout() = runBlocking {
        val photos = FakePhotoOutput(flashModes = setOf(PhotoFlash.OFF))
        val capture = capture(photos, upright())
        capture.takePicture((folder / "auto.jpg").toString(), PictureOptions(flash = FlashMode.AUTO))
        assertEquals(PhotoFlash.OFF, photos.requests.single().flash)
        assertEquals(false, capture.canFlash)
    }

    /** A recording keeps to what the viewfinder shows, shrunk to its quality's lines. */
    @Test
    fun aRecordingIsCutAndShrunkAsAsked() = runBlocking {
        val outputs = object : RecordingOutputs {
            /** Where frames go, once the recording takes them. */
            @Volatile
            var sinkOf: SampleSink? = null

            override val audioFormat: AudioTrackFormat? = null
            override fun lock(orientation: CaptureOrientation) = Unit
            override fun send(sink: SampleSink?) {
                if (sink != null) sinkOf = sink
            }
            override fun close() = Unit
        }
        // The right half of a 1280 x 960 frame is 640 x 960, which LOW shrinks to 480 x 720.
        val capture = IosCameraCapture(
            null, { outputs }, { CaptureView(upright().orientation, Rect(0.5f, 0f, 1f, 1f), 0, false) },
            io = MediaIo(temporaryDirectory = folder))
        val path = (folder / "small.mov").toString()
        val started = coroutineScope {
            val starting = async {
                capture.startRecording(path, RecordingOptions(audio = false, quality = CaptureQuality.LOW))
            }
            var index = 0L
            val start = HostClock.nowNanos()
            while (!starting.isCompleted || index < 20) {
                outputs.sinkOf?.let { target ->
                    val pts = start + index * FRAME_NANOS
                    SampleBuffer.adopt(syntheticVideoBuffer(1280, 960, GREY, pts, FRAME_NANOS))
                        .use { target.video(it) }
                    index++
                }
                delay(FRAME_NANOS / 1_000_000)
            }
            starting.await()
        }
        started.stop()
        started.finished()

        val track = videoTrackOf(path)
        assertEquals(480.0 to 720.0, track.naturalSize.useContents { width to height })
    }

    /** A capture of [photos], seeing the viewfinder as [view], writing into [folder]. */
    private fun capture(photos: PhotoOutput, view: CaptureView): IosCameraCapture =
        IosCameraCapture(photos, { null }, { view }, io = MediaIo(temporaryDirectory = folder))

    /** A viewfinder showing all of a back camera's frame, held in portrait. */
    private fun upright(): CaptureView = CaptureView(CaptureOrientation(1, false), null, 90, false)

    /** The video track of the movie at [path]. */
    private fun videoTrackOf(path: String): AVAssetTrack {
        val asset = AVURLAsset(NSURL.fileURLWithPath(path), null)
        var tracks: List<AVAssetTrack> = emptyList()
        val done = dispatch_semaphore_create(0)
        asset.loadTracksWithMediaType(AVMediaTypeVideo!!) { loaded, _ ->
            tracks = loaded.orEmpty().filterIsInstance<AVAssetTrack>()
            dispatch_semaphore_signal(done)
        }
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        return tracks.single()
    }

    private companion object {
        /** A frame's length at 30 frames a second. */
        const val FRAME_NANOS = 1_000_000_000L / 30

        /** The frames' colour. */
        const val GREY = 0xFF808080.toInt()
    }
}
