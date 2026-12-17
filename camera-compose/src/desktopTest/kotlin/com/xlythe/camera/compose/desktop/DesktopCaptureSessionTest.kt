package com.xlythe.camera.compose.desktop

import kotlin.test.assertNull
import androidx.compose.ui.geometry.Rect as ComposeRect
import kotlin.math.abs
import androidx.compose.ui.graphics.ColorMatrix
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.RecordingInset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.DynamicRange
import com.xlythe.camera.compose.CaptureLocation
import com.xlythe.camera.compose.CaptureQuality
import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.ExifBlock
import com.xlythe.camera.compose.FlashMode
import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.PictureFormat
import com.xlythe.camera.compose.PictureOptions
import com.xlythe.camera.compose.RecordingOptions
import com.xlythe.camera.compose.Stabilization
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.Mp4Reader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.Image
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The desktop's own side of the shared commands, through the real session and a viewfinder
 * composed over it: what an open camera says it captures, and pictures and recordings that keep
 * to what the viewfinder shows, mirrored as it mirrors and cut to what it shows. The cameras are
 * GStreamer's SMPTE bars and the microphone a test tone, so nothing opens a camera or microphone.
 */
class DesktopCaptureSessionTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    /** The capture [withCamera] built for the camera it opened. */
    private var built: DesktopCameraCapture? = null

    /** Each camera's capabilities say what it captures, sound only where there's a microphone. */
    @Test
    fun anOpenCameraSaysWhatItCaptures() = runBlocking {
        for (microphone in listOf(TONE, null)) {
            withCamera(CameraFacing.EXTERNAL, microphone) { _, open, _ ->
                with(open.capabilities) {
                    for (capability in listOf(photo, video, snapshot, pause, burst)) {
                        assertEquals(Capability.Supported(Unit), capability)
                    }
                    assertEquals(
                        if (microphone == null) Capability.Unsupported else Capability.Supported(Unit),
                        audio)
                    // No desktop camera API drives a flash.
                    assertEquals(Capability.Unsupported, flash)
                }
            }
        }
    }

    /**
     * A panorama of a test pattern that scrolls as a turning camera's view does: it reports its
     * progress, takes in more than one frame's width, and writes an upright JPEG with its place;
     * a cancelled one writes nothing.
     */
    @Test
    fun aPanoramaFollowsAScrollingPattern() = runBlocking {
        // Scrolls four pixels a frame to the left, as the view does while a camera turns right.
        val scrolling = "videotestsrc is-live=true pattern=pinwheel horizontal-speed=4"
        withCamera(CameraFacing.EXTERNAL, null, source = scrolling) { session, open, folder ->
            assertEquals(Capability.Supported(Unit), open.capabilities.panorama)
            val gone = folder.resolve("gone.jpg").toString()
            val cancelled = session.startPanorama(MediaDestination.File(gone))
            cancelled.cancel()
            assertFailsWith<CaptureException> { cancelled.await() }
            assertTrue(!File(gone).exists())

            val path = folder.resolve("panorama.jpg").toString()
            val place = CaptureLocation.Given(GeoLocation(48.8584, 2.2945))
            val panorama = session.startPanorama(MediaDestination.File(path), PictureOptions(location = place))
            val started = System.nanoTime()
            val swept = withTimeout(30_000) { panorama.progress.first { it.sweep >= 0.1f } }
            val media = panorama.finish()
            println("desktop panorama: ${(System.nanoTime() - started) / 1_000_000} ms to $swept")

            assertEquals(MediaOrientation.NORMAL, media.orientation)
            val image = ImageIO.read(File(path))
            println("desktop panorama: ${image.width}x${image.height}")
            // A tenth of a whole turn past the first frame, which is 580 pixels on the cylinder.
            assertTrue(image.width > 640 * 1.2, "${image.width}x${image.height}")
            assertTrue(image.height > 480 * 0.85, "${image.width}x${image.height}")
            val exif = assertNotNull(ExifBlock.fromPicture(File(path).readBytes()))
            assertEquals(1L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
            assertTrue(exif.gps.isNotEmpty(), "the place it was taken")
        }
    }

    /** A camera with no capture wired in says it isn't built, rather than failing at the first. */
    @Test
    fun aCameraWithoutCaptureSaysItIsNotBuilt() = runBlocking {
        val record = TestPatternDevices.record(
            runtime.platform.os, 1, TestPatternDevices.rawCaps(640 to 480, format = "BGRA"))
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true"))
        val provider = DesktopCameraProvider(
            GrantedSystem(runtime.platform.os), devices, GstStreamFactory(runtime, devices))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope)
        try {
            val open = assertIs<CameraSessionState.Open>(
                session.open(provider.cameras.value.single().id))
            assertEquals(Capability.NotImplemented, open.capabilities.photo)
            assertEquals(Capability.NotImplemented, open.capabilities.video)
        } finally {
            session.close()
            scope.cancel()
            provider.close()
        }
    }

    /**
     * A picture is what a square viewfinder shows of the bars: their middle, cut square, and for a
     * front camera mirrored as the viewfinder mirrors them, the pixels turned rather than tagged.
     */
    @Test
    fun aPictureKeepsToWhatTheViewfinderShows() = runBlocking {
        for (facing in listOf(CameraFacing.EXTERNAL, CameraFacing.FRONT)) {
            withCamera(facing, TONE) { session, _, folder ->
                val path = folder.resolve("picture.jpg").toString()
                val media = session.takePicture(MediaDestination.File(path))

                assertEquals(MediaOrientation.NORMAL, media.orientation)
                val image = ImageIO.read(File(path))
                assertEquals(480 to 480, image.width to image.height, "$facing: the middle square")
                val left = image.getRGB(2, 60)
                val right = image.getRGB(477, 60)
                val mirrored = facing == CameraFacing.FRONT
                assertTrue(if (mirrored) isBlue(left) else isWhite(left), "$facing left ${argb(left)}")
                assertTrue(if (mirrored) isWhite(right) else isBlue(right), "$facing right ${argb(right)}")
            }
        }
    }

    /**
     * A bracket sets each step's exposure, gives the webcam's frames time to follow, and takes a
     * JPEG of what the viewfinder shows; then it gives the exposure back at the session's
     * compensation. A camera with no exposure control the desktop reaches has no bracket.
     */
    @Test
    fun aBracketTakesAPictureAtEachBias() = runBlocking {
        withCamera(CameraFacing.EXTERNAL, null) { _, open, folder ->
            // A test pattern has no exposure to step: unsupported where it stands in for a Mac's
            // own camera, and otherwise not implemented, as no controls are reached.
            assertTrue(open.capabilities.exposureBracket !is Capability.Supported)
            val capture = assertNotNull(built)
            val biases = mutableListOf<Float>()
            capture.exposureSteps = {
                object : ExposureSteps {
                    override suspend fun step(ev: Float) {
                        biases += ev
                    }

                    override suspend fun finish(compensation: Float) {
                        biases += compensation
                    }
                }
            }
            val directory = Files.createDirectory(folder.resolve("bracket")).toString()

            val taken = capture.takeExposureBracket(
                directory, listOf(-1f, 0f, 1f), PictureOptions(FlashMode.OFF), 0.5f).toList()

            assertEquals(listOf(-1f, 0f, 1f, 0.5f), biases)
            assertEquals(3, taken.size)
            for (picture in taken) {
                val image = ImageIO.read(File(picture.path))
                assertEquals(480 to 480, image.width to image.height, "the middle square")
            }
        }
    }

    /**
     * The desktop writes JPEG and PNG from the camera's frame, each with its place, and says why
     * it writes no other: HEIF has no encoder here yet, and a webcam has no RAW or Ultra HDR.
     */
    @Test
    fun eachPictureFormatIsWrittenOrSaysWhyNot() = runBlocking {
        withCamera(CameraFacing.EXTERNAL, null) { session, open, folder ->
            val formats = open.capabilities.pictureFormats
            assertEquals(Capability.Supported(Unit), formats[PictureFormat.JPEG])
            assertEquals(Capability.Supported(Unit), formats[PictureFormat.PNG])
            assertEquals(Capability.NotImplemented, formats[PictureFormat.HEIF])
            assertEquals(Capability.Unsupported, formats[PictureFormat.RAW])
            assertEquals(Capability.Unsupported, formats[PictureFormat.ULTRA_HDR])
            assertEquals(
                ControlFailure.Unsupported,
                assertFailsWith<ControlException> { session.setPictureFormat(PictureFormat.RAW) }.failure)
            val place = CaptureLocation.Given(GeoLocation(35.6586, 139.7454))

            for (format in listOf(PictureFormat.PNG, PictureFormat.JPEG)) {
                session.setPictureFormat(format)
                val path = folder.resolve("picture.${format.name.lowercase()}").toString()
                val media = session.takePicture(MediaDestination.File(path), PictureOptions(location = place))
                assertEquals(format.mimeType, media.mimeType)
                val bytes = File(path).readBytes()
                val image = ImageIO.read(File(path))
                assertEquals(480 to 480, image.width to image.height, "$format: the middle square")
                val exif = assertNotNull(ExifBlock.fromPicture(bytes), "$format's EXIF")
                assertEquals(1L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
                assertTrue(exif.gps.isNotEmpty(), "$format: the place it was taken")
            }
        }
    }

    /** A recording is what a square viewfinder shows too, with the sound beside it. */
    @Test
    fun aRecordingKeepsToWhatTheViewfinderShows() = runBlocking {
        withCamera(CameraFacing.FRONT, TONE) { session, _, folder ->
            val path = folder.resolve("recording.mp4").toString()
            val recording = session.startRecording(
                MediaDestination.File(path), RecordingOptions(audio = true))
            delay(1_000)
            recording.stop()

            val tracks = Mp4Reader(File(path)).tracks
            val video = tracks.single { it.handler == "vide" }
            assertEquals(480 to 480, video.width to video.height)
            assertTrue(video.decodeTimes.size >= 20, "${video.decodeTimes.size} frames in a second")
            assertEquals("mp4a", tracks.single { it.handler == "soun" }.codec)
        }
    }

    /**
     * A camera streaming 120 frames a second records at a steady 30 by leaving frames out, and
     * slow motion at 120 spread out four times, without sound though a microphone is there; one
     * streaming 30 lists no slow motion. Neither can steady its frames or record HDR.
     */
    @Test
    fun aRecordingTakesTheFrameRateAndSlowMotionSet() = runBlocking {
        withCamera(CameraFacing.EXTERNAL, TONE, rate = "120/1") { session, open, folder ->
            assertEquals(Capability.Supported(listOf(24, 25, 30, 48, 50, 60)), open.capabilities.videoFrameRates)
            assertEquals(Capability.Supported(listOf(120)), open.capabilities.slowMotionFrameRates)
            assertEquals(
                Capability.Unsupported, open.capabilities.stabilization.getValue(Stabilization.OFF))
            assertEquals(
                Capability.Unsupported, open.capabilities.dynamicRanges.getValue(DynamicRange.HDR))
            assertEquals(
                Capability.Supported(Unit), open.capabilities.dynamicRanges.getValue(DynamicRange.SDR))

            session.setVideoFrameRate(30)
            val steady = record(session, folder, "steady.mp4").single { it.handler == "vide" }
            val gaps = steady.decodeTimes.zipWithNext { a, b -> (b - a).toDouble() / steady.timescale }
            assertTrue(steady.decodeTimes.size in 20..36, "${steady.decodeTimes.size} frames in a second")
            assertTrue(gaps.all { kotlin.math.abs(it * 30 - Math.round(it * 30)) < 0.01 }, "on 30's beat: $gaps")

            session.setSlowMotionFrameRate(120)
            val tracks = record(session, folder, "slow.mp4")
            val slow = tracks.single { it.handler == "vide" }
            val seconds = (slow.decodeTimes.last() - slow.decodeTimes.first()).toDouble() / slow.timescale
            assertTrue(tracks.none { it.handler == "soun" }, "no sound")
            assertTrue(seconds in 2.4..4.4, "a second slowed four times plays $seconds s")
            println("VideoModes steady=${steady.decodeTimes.size} frames slow=${slow.decodeTimes.size} frames over $seconds s")
        }
        withCamera(CameraFacing.EXTERNAL, null, rate = "30/1") { _, open, _ ->
            assertEquals(Capability.Supported(listOf(24, 25, 30)), open.capabilities.videoFrameRates)
            assertEquals(Capability.Unsupported, open.capabilities.slowMotionFrameRates)
        }
    }

    /** Records a second, with sound asked for, into [name] in [folder], and returns its tracks. */
    private suspend fun record(session: CameraSession, folder: Path, name: String): List<Mp4Reader.Track> {
        val path = folder.resolve(name).toString()
        val recording = session.startRecording(MediaDestination.File(path), RecordingOptions(audio = true))
        delay(1_000)
        recording.stop()
        return Mp4Reader(File(path)).tracks
    }

    /**
     * Pictures and recordings shrink to their quality's lines, keeping what the viewfinder shows:
     * the middle 960 x 960 of a 1280 x 960 camera.
     */
    @Test
    fun capturesShrinkToTheirQuality() = runBlocking {
        withCamera(CameraFacing.EXTERNAL, null, 1280 to 960) { session, _, folder ->
            for ((quality, side) in listOf(
                CaptureQuality.LOW to 480, CaptureQuality.MEDIUM to 720,
                CaptureQuality.HIGH to 960, CaptureQuality.MAX to 960,
            )) {
                val path = folder.resolve("$quality.jpg").toString()
                session.takePicture(MediaDestination.File(path), PictureOptions(quality = quality))
                val image = ImageIO.read(File(path))
                assertEquals(side to side, image.width to image.height, "$quality picture")
            }

            val path = folder.resolve("low.mp4").toString()
            val recording = session.startRecording(
                MediaDestination.File(path),
                RecordingOptions(audio = false, quality = CaptureQuality.LOW))
            delay(500)
            recording.stop()
            val video = Mp4Reader(File(path)).tracks.single { it.handler == "vide" }
            assertEquals(480 to 480, video.width to video.height, "LOW recording")
        }
    }

    /**
     * Two test sources, a blue one opened and a red one beside it: the blue camera lists the red
     * one for an inset and not itself; the inset shows red, over a look that greys the blue, at
     * the same place in the viewfinder and in a picture; and asking for an unlisted camera, the
     * open one, draws none and fails nothing.
     */
    @Test
    fun anInsetShowsTheSecondCameraAtTheSamePlaceInThePreviewAndTheCaptures() = runBlocking {
        val folder = Files.createTempDirectory("inset")
        val os = runtime.platform.os
        val caps = TestPatternDevices.rawCaps(640 to 480, format = "BGRA")
        val main = TestPatternDevices.record(os, 1, caps, facing = CameraFacing.BACK)
        val second = TestPatternDevices.record(os, 2, caps, facing = CameraFacing.FRONT)
        val devices = TestPatternDevices(
            runtime,
            mapOf(
                main to "videotestsrc is-live=true pattern=blue",
                second to "videotestsrc is-live=true pattern=red"))
        val io = MediaIo(temporaryDirectory = folder.toOkioPath())
        val provider = DesktopCameraProvider(
            GrantedSystem(os), devices, GstStreamFactory(runtime, devices),
            captures = { preview -> DesktopCameraCapture(runtime, preview, { null }, io) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope, io = io)
        val scene = ImageComposeScene(320, 320, Density(1f)) { Viewfinder(session, Modifier.fillMaxSize()) }
        try {
            val cameras = provider.cameras.value
            val blue = cameras.single { it.facing == CameraFacing.BACK }.id
            val red = cameras.single { it.facing == CameraFacing.FRONT }.id
            val open = assertIs<CameraSessionState.Open>(session.open(blue))
            assertEquals(Capability.Supported(listOf(red)), open.capabilities.recordingInset)

            session.setRecordingInset(RecordingInset(blue, INSET))
            renderUntil(scene) { it.pixel(10, 60) != 0 }.close()
            delay(500)
            renderUntil(scene) { true }.use { assertNull(redBox(it.width, it.height, it::pixel), "unlisted") }

            session.setLook(Look(ColorMatrix().apply { setToSaturation(0f) }))
            session.setRecordingInset(RecordingInset(red, INSET))
            val (preview, outside) = renderUntil(scene) { isRed(it.pixel(240, 240)) }.use {
                redBox(it.width, it.height, it::pixel) to it.pixel(40, 40)
            }
            val path = folder.resolve("picture.jpg").toString()
            session.takePicture(MediaDestination.File(path))
            val picture = ImageIO.read(File(path))
            val captured = redBox(picture.width, picture.height, picture::getRGB)
            println("Inset asked=$INSET preview=$preview picture=$captured")
            assertTrue(isGrey(outside), "the look greys the open camera: ${argb(outside)}")
            for ((box, what) in listOf(preview to "preview", captured to "picture")) {
                assertTrue(box != null, what)
                for ((asked, seen) in listOf(
                    INSET.left to box.left, INSET.top to box.top, INSET.right to box.right, INSET.bottom to box.bottom,
                )) {
                    assertTrue(abs(asked - seen) < 0.03f, "$what: $asked against $seen")
                }
            }
        } finally {
            scene.close()
            session.close()
            scope.cancel()
            provider.close()
            folder.toFile().deleteRecursively()
        }
    }

    /** The red box in a [width] x [height] picture read by [pixel], as fractions of it. */
    private fun redBox(width: Int, height: Int, pixel: (Int, Int) -> Int): ComposeRect? {
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (y in 0 until height step 2) for (x in 0 until width step 2) {
            if (!isRed(pixel(x, y))) continue
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x + 2)
            bottom = maxOf(bottom, y + 2)
        }
        if (right < 0) return null
        return ComposeRect(left / width.toFloat(), top / height.toFloat(), right / width.toFloat(), bottom / height.toFloat())
    }

    /**
     * Opens a camera facing [facing], [size] in pixels, showing [source], SMPTE bars unless it
     * says otherwise, on a session in a square viewfinder, with [microphone] for sound, and runs
     * [test] once the viewfinder shows it.
     */
    private suspend fun withCamera(
        facing: CameraFacing,
        microphone: AudioInput?,
        size: Pair<Int, Int> = 640 to 480,
        source: String = "videotestsrc is-live=true pattern=smpte",
        rate: String = "30/1",
        test: suspend (CameraSession, CameraSessionState.Open, Path) -> Unit,
    ) {
        val folder = Files.createTempDirectory("capture")
        val os = runtime.platform.os
        val record = TestPatternDevices.record(
            os, 1, TestPatternDevices.rawCaps(size, format = "BGRA", rate = rate), facing = facing)
        // SMPTE bars: white at the left of the frame, blue at the right.
        val devices = TestPatternDevices(runtime, mapOf(record to source))
        val io = MediaIo(temporaryDirectory = folder.toOkioPath())
        val provider = DesktopCameraProvider(
            GrantedSystem(os), devices, GstStreamFactory(runtime, devices),
            captures = { preview ->
                DesktopCameraCapture(runtime, preview, { microphone }, io).also { built = it }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope, io = io)
        val scene = ImageComposeScene(320, 320, Density(1f)) {
            Viewfinder(session, Modifier.fillMaxSize())
        }
        try {
            val open = assertIs<CameraSessionState.Open>(
                session.open(provider.cameras.value.single().id))
            renderUntil(scene) { it.pixel(10, 60) != 0 }.close()
            test(session, open, folder)
        } finally {
            scene.close()
            session.close()
            scope.cancel()
            provider.close()
            folder.toFile().deleteRecursively()
        }
    }

    /** Renders [scene] until [done] says what it drew is ready, and returns that image. */
    private fun renderUntil(scene: ImageComposeScene, done: (Image) -> Boolean): Image {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            Snapshot.sendApplyNotifications()
            val image = scene.render(System.nanoTime())
            if (done(image)) return image
            image.close()
            Thread.sleep(20)
        }
        fail("Nothing was drawn")
    }

    private companion object {
        /** A test tone in place of a microphone. */
        val TONE = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")

        /** Whether RGB [color] is SMPTE's white bar, 75% or full, give or take JPEG's loss. */
        /** Where the inset goes: the lower right, off the middle, not square. */
        val INSET = ComposeRect(0.55f, 0.6f, 0.95f, 0.9f)

        fun isRed(color: Int): Boolean =
            (color ushr 16 and 0xff) > 0xc0 && (color ushr 8 and 0xff) < 0x50 && (color and 0xff) < 0x50

        fun isGrey(color: Int): Boolean = listOf(16, 8, 0).map { color ushr it and 0xff }
            .let { it.max() - it.min() < 0x18 }

        fun isWhite(color: Int): Boolean = listOf(16, 8, 0).all { (color ushr it and 0xff) > 0xa0 }

        /** Whether RGB [color] is SMPTE's blue bar, give or take JPEG's loss. */
        fun isBlue(color: Int): Boolean =
            (color and 0xff) > 0xa0 && (color ushr 16 and 0xff) < 0x40 && (color ushr 8 and 0xff) < 0x40
    }
}
