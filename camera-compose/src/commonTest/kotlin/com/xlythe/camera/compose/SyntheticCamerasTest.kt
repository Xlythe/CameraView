package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The test cameras the library makes itself, over encoders that record what they're given: the
 * frames stream live, and each capture takes the part of the frame the viewfinder shows,
 * mirrored as it shows a front camera's, recordings pausing and stopping as the session asks.
 */
class SyntheticCamerasTest {
    /** Where the tests' files go. */
    private val folder: Path =
        (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "camera-compose-test-${Random.nextLong().toULong()}")
            .also { FileSystem.SYSTEM.createDirectories(it) }

    /** The encoders, which keep what they're given. */
    private val media = RecordingMedia()

    /** The cameras. */
    private val provider = SyntheticCameraProvider(media, library = null)

    @AfterTest
    fun cleanUp() {
        provider.close()
        FileSystem.SYSTEM.deleteRecursively(folder)
    }

    /** Opens [camera] and returns it once opened. */
    private fun open(camera: CameraInfo): OpenedCamera {
        val opened = CompletableDeferred<OpenedCamera>()
        provider.open(camera, null, object : CameraCallback {
            override fun onOpened(
                camera: OpenedCamera,
                format: CameraFormat,
                capabilities: CameraCapabilities,
            ) {
                assertEquals(SyntheticCameraProvider.FORMAT, format)
                assertEquals(Capability.Unsupported, capabilities.audio)
                opened.complete(camera)
            }

            override fun onCapabilitiesChanged(capabilities: CameraCapabilities) = Unit
            override fun onInterrupted(reason: InterruptionReason) = Unit
            override fun onInterruptionEnded() = Unit
            override fun onFailed(failure: CameraFailure) {
                opened.completeExceptionally(AssertionError("Failed: $failure"))
            }
        })
        return opened.getCompleted()
    }

    @Test
    fun aBackAndAFrontCameraNeedNoPermission() {
        assertEquals(
            listOf(CameraFacing.BACK, CameraFacing.FRONT),
            provider.cameras.value.map { it.facing })
        for (permission in Permission.entries) {
            assertEquals(PermissionStatus.GRANTED, provider.permissionStatus(permission).value)
        }
    }

    @Test
    fun framesStreamLiveToAnalysis() = runTest {
        val camera = open(SyntheticCameraProvider.FRONT)
        val frames = mutableListOf<String>()
        val enough = CompletableDeferred<Unit>()
        val analysis = camera.frames!!.start(FrameOptions(FrameFormat.BGRA_8888)) { frame ->
            frames += "${frame.width}x${frame.height} ${frame.mirrored} ${frame.timestampNanos}"
            if (frames.size == 10) enough.complete(Unit)
        }
        withContext(Dispatchers.Default) { withTimeout(5_000) { enough.await() } }
        analysis.close()
        camera.close()

        assertTrue(frames.all { it.startsWith("640x480 true ") }, "$frames")
        val stamps = frames.map { it.substringAfterLast(' ').toLong() }
        assertEquals(stamps.sorted(), stamps)
        // Ten frames at 30 a second take about a third of a second.
        assertTrue(stamps.last() - stamps.first() in 200_000_000L..900_000_000L, "$stamps")
    }

    @Test
    fun aPictureIsThePartTheViewfinderShowsMirroredAsItShowsIt() = runTest {
        val camera = open(SyntheticCameraProvider.FRONT)
        // A portrait viewfinder over the landscape frames, which shows their middle.
        val transform = previewTransform(
            camera.preview!!.geometry.value!!, Size(300f, 400f), ContentScale.Crop,
            Alignment.Center, LayoutDirection.Ltr)!!
        val shown = assertNotNull(transform.visibleFrame)
        setVisibleFrame(camera, shown)

        val path = (folder / "picture.jpg").toString()
        withContext(Dispatchers.Default) {
            camera.capture!!.takePicture(path, PictureOptions(), PictureFormat.JPEG)
        }
        camera.close()

        val picture = media.pictures.single()
        // 360x480 of the 640x480 frame: its middle 3:4.
        assertEquals(360, picture.width)
        assertEquals(480, picture.height)
        assertTrue(FileSystem.SYSTEM.exists(folder / "picture.jpg"))
        // Mirrored: some frame's shown region, its columns reversed, and not as it was.
        val region = IntRegion.of(shown, TestPattern.WIDTH, TestPattern.HEIGHT)
        val frame = (0L..300L).firstOrNull {
            TestPattern.pixels(CameraFacing.FRONT, it, region, mirrored = true).contentEquals(picture.bgra)
        }
        assertNotNull(frame, "the picture is a frame's shown region, mirrored")
        assertFalse(
            TestPattern.pixels(CameraFacing.FRONT, frame, region, mirrored = false)
                .contentEquals(picture.bgra))
    }

    @Test
    fun aRecordingTakesEveryFrameButThePausedOnesUntilItStops() = runTest {
        val camera = open(SyntheticCameraProvider.BACK)
        val path = (folder / "video.mp4").toString()
        val recording = withContext(Dispatchers.Default) {
            val recording = camera.capture!!.startRecording(path, RecordingOptions(audio = false))
            delay(500)
            recording.pause()
            delay(500)
            recording.resume()
            delay(500)
            recording.stop()
            recording
        }
        assertEquals(MediaOrientation.NORMAL, recording.finished())
        camera.close()

        val video = media.videos.single()
        assertTrue(video.finished)
        assertFalse(video.abandoned)
        assertEquals(640 to 480, video.width to video.height)
        val stamps = video.stamps
        assertEquals(stamps.sorted(), stamps)
        // About a second of frames, with no gap where it paused.
        assertTrue(stamps.size in 20..40, "${stamps.size} frames")
        val gaps = stamps.zipWithNext { a, b -> b - a }
        assertTrue(gaps.all { it < 100_000_000L }, "a gap of ${gaps.maxOrNull()} ns")
    }

    @Test
    fun aRecordingEndsAtItsLongestDuration() = runTest {
        val camera = open(SyntheticCameraProvider.BACK)
        val path = (folder / "limited.mp4").toString()
        withContext(Dispatchers.Default) {
            val recording = camera.capture!!.startRecording(
                path, RecordingOptions(audio = false, maxDuration = kotlin.time.Duration.parse("300ms")))
            withTimeout(3_000) { recording.finished() }
        }
        camera.close()

        val stamps = media.videos.single().stamps
        assertTrue(stamps.last() < 300_000_000L, "the last frame at ${stamps.last()} ns")
        assertTrue(stamps.size >= 5)
    }

    /** Sets the part of the frame [camera]'s viewfinder shows, as composing its preview would. */
    private fun setVisibleFrame(camera: OpenedCamera, shown: Rect) {
        (camera as SyntheticCamera).visibleFrame = shown
    }
}

/** Encoders that keep what they're given. */
private class RecordingMedia : SyntheticMedia {
    /** A picture as it was given. */
    class Picture(val bgra: ByteArray, val width: Int, val height: Int)

    /** A video as it was written. */
    class Video(val width: Int, val height: Int) {
        val stamps = mutableListOf<Long>()
        var finished = false
        var abandoned = false
    }

    val pictures = mutableListOf<Picture>()
    val videos = mutableListOf<Video>()

    override val pictureFormats: Set<PictureFormat> = setOf(PictureFormat.JPEG)

    override val videoType: MimeType = MimeType.MP4

    override fun encodePicture(bgra: ByteArray, width: Int, height: Int, format: PictureFormat): ByteArray {
        pictures += Picture(bgra, width, height)
        return byteArrayOf(1, 2, 3)
    }

    override fun startVideo(
        path: String,
        width: Int,
        height: Int,
        frameRate: Int,
        location: GeoLocation?,
    ): SyntheticVideo {
        val video = Video(width, height).also { videos += it }
        return object : SyntheticVideo {
            override fun append(bgra: ByteArray, ptsNanos: Long) {
                assertEquals(width * height * 4, bgra.size)
                video.stamps += ptsNanos
            }

            override suspend fun finish(): Boolean {
                video.finished = true
                return video.stamps.isNotEmpty()
            }

            override fun abandon() {
                video.abandoned = true
            }
        }
    }
}
