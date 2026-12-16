@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.IntSize
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVErrorSessionNotRunning
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.NSNumber
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds

class IosStillCaptureTest {
    /** A directory of this test's own, deleted after it. */
    private val directory: Path =
        (NSTemporaryDirectory() + "still-${Random.nextLong().toULong()}").toPath().also {
            FileSystem.SYSTEM.createDirectories(it)
        }

    @AfterTest
    fun deleteDirectory() {
        FileSystem.SYSTEM.deleteRecursively(directory)
    }

    /** Where the preview is, as the tests turn the device. */
    private var preview = CaptureOrientation(videoOrientation = 1, mirrored = false)

    /** A location the app gives, in the southern and western hemispheres and below sea level. */
    private val location = GeoLocation(
        latitude = -33.856785,
        longitude = -151.215302,
        altitude = -12.5,
        accuracy = 4f,
        speed = 2.5f,
        bearing = 271f,
        time = 1_765_700_000_123,
    )

    /**
     * A motion photo is the camera's JPEG with its Live Photo movie's video after it, encoded
     * again as MP4 without its sound and turned upright in its pixels as the still is once
     * turned, the still where the movie showed it, and the movie deleted; a camera without Live
     * Photos refuses one.
     */
    @Test
    fun aMotionPhotoIsTheJpegWithItsLiveMoviesVideoAfterIt() = runBlocking {
        val output = FakePhotoOutput()
        val capture = IosStillCapture(output, { preview })
        assertTrue(capture.setLivePhotos(true))
        val picture = capture.take(StillRequest(motion = true))

        val extras = PictureExtras.read(picture.bytes)
        val clip = assertNotNull(extras.clip, "a clip")
        assertEquals(FakePhotoOutput.MOVIE_STILL_US, clip.presentationUs)
        assertEquals("1", extras.xmp?.get(XmpPacket.NS_CAMERA, "MotionPhoto"))
        assertEquals(picture.bytes.size - clip.mp4.size, clip.cutAt, "the clip ends the file")
        val still = picture.bytes.copyOfRange(0, clip.cutAt)
        assertEquals(64 to 48, readImage(still).let { it.width to it.height }, "the camera's JPEG")
        val mp4 = directory / "clip.mp4"
        FileSystem.SYSTEM.write(mp4) { write(clip.mp4) }
        val info = assertNotNull(Mp4Info.read(mp4.toString()), "an MP4")
        assertEquals("ftyp", clip.mp4.copyOfRange(4, 8).decodeToString())
        assertTrue(clip.mp4.copyOfRange(8, 12).decodeToString() != "qt  ", "not QuickTime's brand")
        val video = assertNotNull(info.video)
        assertEquals("avc1", video.format)
        assertTrue(video.sampleCount >= FakePhotoOutput.MOVIE_FRAMES - 5, "${video.sampleCount} frames")
        // Portrait, as the preview was: turned in its pixels, as nothing need turn it to play.
        assertEquals(FakePhotoOutput.MOVIE_HEIGHT to FakePhotoOutput.MOVIE_WIDTH, video.storedWidth to video.storedHeight)
        assertEquals(0 to false, video.rotationDegrees to video.mirrored)
        assertEquals(corners(readImage(still).upright), corners(clipFrame(mp4, clip.presentationUs, video)))
        assertEquals(null, info.audio, "silent")
        assertTrue(info.durationUs in 2_900_000L..3_100_000L, "${info.durationUs} µs")
        val movie = assertNotNull(output.requests.last().movie)
        assertFalse(FileSystem.SYSTEM.exists(movie.toPath()), "the Live Photo movie is deleted")
        println("IOS-SIM motion photo: ${picture.bytes.size} bytes, clip ${clip.mp4.size} bytes, " +
            "${info.durationUs} µs, ${video.sampleCount} frames, still at ${clip.presentationUs} µs")

        val without = IosStillCapture(FakePhotoOutput(livePhotos = LivePhotoSupport.NEVER), { preview })
        assertFalse(without.setLivePhotos(true))
        Unit
    }

    /**
     * A motion photo's clip keeps the part of the frame the viewfinder showed, turned and
     * mirrored as the still is, so both show what the preview did: a 16:9 part of the frame from
     * the back camera held upright, and from a front camera's mirrored preview held upright and
     * on its side.
     */
    @Test
    fun aMotionPhotosClipIsCutTurnedAndMirroredAsItsStillIs() = runBlocking {
        val crop = Rect(0f, 0f, 1f, 0.75f)
        for (held in listOf(CaptureOrientation(1, false), CaptureOrientation(1, true), CaptureOrientation(3, true))) {
            preview = held
            val capture = IosStillCapture(FakePhotoOutput(), { preview })
            assertTrue(capture.setLivePhotos(true))
            val picture = capture.take(StillRequest(crop = crop, motion = true))

            val clip = assertNotNull(PictureExtras.read(picture.bytes).clip, "a clip")
            val still = readImage(picture.bytes.copyOfRange(0, clip.cutAt)).upright
            val mp4 = directory / "clip-${held.videoOrientation}-${held.mirrored}.mp4"
            FileSystem.SYSTEM.write(mp4) { write(clip.mp4) }
            val video = assertNotNull(Mp4Info.read(mp4.toString())?.video)
            // The still's 64 x 36 of the sensor's 64 x 48 and the movie's 160 x 90 of its
            // 160 x 120, each upright.
            assertEquals(
                still[0].size * 5 / 2 to still.size * 5 / 2, video.storedWidth to video.storedHeight, "$held")
            assertEquals(corners(still), corners(clipFrame(mp4, clip.presentationUs, video)), "$held")
            println("IOS-SIM motion photo clip, preview $held: ${video.storedWidth}x${video.storedHeight}, " +
                "corners ${corners(still)}")
        }
    }

    /** The frame of the clip at [path] showing at [atUs], as a player shows it, as 0xRRGGBB rows. */
    private suspend fun clipFrame(path: Path, atUs: Long, video: Mp4Info.Track): Array<IntArray> {
        val media = IosMedia(MediaIo(temporaryDirectory = directory), sound = false)
        val frame = media.videoFrame(path.toString(), atUs.microseconds, IntSize(video.storedWidth, video.storedHeight))
            .toPixelMap()
        return Array(frame.height) { y -> IntArray(frame.width) { x -> frame[x, y].toArgb() and 0xFFFFFF } }
    }

    @Test
    fun jpegAndHeifKeepTheirSizeOrientationAndLocation() = runTest {
        val output = FakePhotoOutput()
        val capture = IosStillCapture(output, { preview })
        for (codec in listOf(PhotoCodec.JPEG, PhotoCodec.HEIF)) {
            val path = directory / "picture.${codec.mimeType.extension}"
            val orientation = capture.takePicture(
                path.toString(), StillRequest(codec, metadata = CaptureMetadata(location)))

            val image = readImage(FileSystem.SYSTEM.read(path) { readByteArray() })
            assertEquals(codec.typeIdentifier, image.type)
            assertEquals(64 to 48, image.width to image.height, "stored as the sensor sees it")
            assertEquals(MediaOrientation.ROTATE_90, orientation)
            assertEquals(6, (image.properties[PhotoKeys.orientation] as NSNumber).intValue)
            // Turned upright, it's portrait, as the preview showed it.
            assertEquals(48, image.upright[0].size)
            assertEquals(64, image.upright.size)

            val gps = image.properties[PhotoKeys.gps] as Map<*, *>
            // EXIF holds degrees, minutes and seconds to a hundredth: about 30 cm.
            assertEquals(33.856785, (gps[PhotoKeys.latitude] as NSNumber).doubleValue, 1e-5)
            assertEquals("S", gps[PhotoKeys.latitudeRef])
            assertEquals(151.215302, (gps[PhotoKeys.longitude] as NSNumber).doubleValue, 1e-5)
            assertEquals("W", gps[PhotoKeys.longitudeRef])
            assertEquals(12.5, (gps[PhotoKeys.altitude] as NSNumber).doubleValue, 1e-3)
            assertEquals(1, (gps[PhotoKeys.altitudeRef] as NSNumber).intValue)
            assertEquals(9.0, (gps[PhotoKeys.speed] as NSNumber).doubleValue, 1e-3)
            assertEquals("K", gps[PhotoKeys.speedRef])
            assertEquals(271.0, (gps[PhotoKeys.track] as NSNumber).doubleValue, 1e-3)
            assertEquals("2025:12:14", gps[PhotoKeys.dateStamp])
            assertTrue((gps[PhotoKeys.timeStamp] as String).startsWith("08:13:20"), "${gps[PhotoKeys.timeStamp]}")
            // The camera's own metadata stays.
            assertEquals("Fake back camera", (image.properties["{Exif}"] as Map<*, *>)["LensModel"])
        }
    }

    @Test
    fun aPictureKeepsOnlyTheViewfindersPartWithItsOrientationAndLocation() = runTest {
        val capture = IosStillCapture(FakePhotoOutput(), { preview })
        for (codec in listOf(PhotoCodec.JPEG, PhotoCodec.HEIF)) {
            // The stored frame's top right quarter, which is green.
            val picture = capture.take(
                StillRequest(codec, metadata = CaptureMetadata(location), crop = Rect(0.5f, 0f, 1f, 0.5f)))

            val image = readImage(picture.bytes)
            assertEquals(codec.typeIdentifier, image.type)
            assertEquals(32 to 24, image.width to image.height)
            assertEquals(MediaOrientation.ROTATE_90, picture.orientation)
            assertEquals(6, (image.properties[PhotoKeys.orientation] as NSNumber).intValue)
            assertEquals(listOf("green", "green", "green", "green"), corners(image.upright))
            assertEquals("S", (image.properties[PhotoKeys.gps] as Map<*, *>)[PhotoKeys.latitudeRef])
        }
        // The whole frame is the camera's own file, encoded once.
        val whole = capture.take(StillRequest(crop = Rect(0f, 0f, 1f, 1f)))
        assertEquals(64 to 48, readImage(whole.bytes).let { it.width to it.height })
    }

    @Test
    fun withoutALocationNothingOfOneIsWritten() = runTest {
        val capture = IosStillCapture(FakePhotoOutput(), { preview })
        val path = directory / "plain.jpg"
        capture.takePicture(path.toString(), StillRequest())

        val image = readImage(FileSystem.SYSTEM.read(path) { readByteArray() })
        assertEquals(null, image.properties[PhotoKeys.gps])
    }

    @Test
    fun eachPictureTurnsAndMirrorsAsThePreviewDidWhenItWasTaken() = runTest {
        val output = FakePhotoOutput()
        val capture = IosStillCapture(output, { preview })
        // Each of the preview's orientations, then each mirrored, as a front camera's is.
        val expected = mapOf(
            CaptureOrientation(3, false) to MediaOrientation.NORMAL,
            CaptureOrientation(1, false) to MediaOrientation.ROTATE_90,
            CaptureOrientation(4, false) to MediaOrientation.ROTATE_180,
            CaptureOrientation(2, false) to MediaOrientation.ROTATE_270,
            CaptureOrientation(3, true) to MediaOrientation.FLIP_HORIZONTAL,
            CaptureOrientation(1, true) to MediaOrientation.TRANSPOSE,
            CaptureOrientation(4, true) to MediaOrientation.FLIP_VERTICAL,
            CaptureOrientation(2, true) to MediaOrientation.TRANSVERSE,
        )
        for ((orientation, upright) in expected) {
            preview = orientation
            val picture = capture.take(StillRequest())
            assertEquals(orientation, output.requests.last().orientation, "the preview's, read at capture")
            assertEquals(upright, picture.orientation, "$orientation")
            // A viewer turning the file as its EXIF says shows what the returned orientation says.
            assertEquals(uprightCorners(upright), corners(readImage(picture.bytes).upright), "$orientation")
        }
    }

    @Test
    fun theFlashIsAskedForAsRequestedAndRefusedWhereTheCameraHasNone() = runTest {
        val output = FakePhotoOutput(flashModes = setOf(PhotoFlash.OFF, PhotoFlash.AUTO))
        val capture = IosStillCapture(output, { preview })
        capture.take(StillRequest(flash = PhotoFlash.AUTO))
        assertEquals(PhotoFlash.AUTO, output.requests.single().flash)

        val failure = assertFailsWith<IosCaptureException> { capture.take(StillRequest(flash = PhotoFlash.ON)) }
        assertEquals(IosCaptureFailure.Unsupported("flash ON"), failure.failure)
        assertEquals(1, output.requests.size, "nothing was asked of the camera")
    }

    @Test
    fun aCodecTheCameraLacksIsUnsupported() = runTest {
        val output = FakePhotoOutput(codecs = setOf(PhotoCodec.JPEG))
        val capture = IosStillCapture(output, { preview })
        val path = directory / "never.heic"

        val failure = assertFailsWith<IosCaptureException> {
            capture.takePicture(path.toString(), StillRequest(PhotoCodec.HEIF))
        }
        assertEquals(IosCaptureFailure.Unsupported("HEIF pictures"), failure.failure)
        assertTrue(output.requests.isEmpty())
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun aFailedCaptureLeavesNoFile() = runTest {
        val output = FakePhotoOutput().apply { failWith = -11803 }
        val capture = IosStillCapture(output, { preview })

        val failure = assertFailsWith<IosCaptureException> {
            capture.takePicture((directory / "failed.jpg").toString(), StillRequest())
        }
        assertEquals(IosCaptureFailure.CameraFailed(-11803), failure.failure)
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun aCancelledCaptureWritesNothingWhenThePictureComesLater() = runTest {
        val output = FakePhotoOutput().apply { hold = true }
        val capture = IosStillCapture(output, { preview })
        val path = directory / "cancelled.jpg"
        val taking = async(start = CoroutineStart.UNDISPATCHED) {
            capture.takePicture(path.toString(), StillRequest())
        }
        assertEquals(1, output.requests.size)
        taking.cancel()
        yield()
        output.deliver()
        yield()

        assertTrue(taking.isCancelled)
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun picturesGoToEachKindOfDestination() = runTest {
        val photos = FakePhotoLibrary(LibraryAccess.AUTHORIZED)
        val io = MediaIo(temporaryDirectory = directory, library = PhotosLibrary(photos))
        val capture = IosStillCapture(FakePhotoOutput(), { preview }, io)

        val memory = capture.capture(MediaDestination.Memory, StillRequest())
        val bytes = assertIs<MediaSource.Memory>(memory.source).bytes
        assertEquals(MimeType.JPEG, memory.mimeType)
        assertEquals(MediaOrientation.ROTATE_90, memory.orientation)
        assertEquals(64, readImage(bytes).width)

        val streamed = mutableListOf<Byte>()
        val progress = mutableListOf<MediaProgress>()
        capture.capture(
            MediaDestination.Stream { chunk -> streamed += chunk.toList() },
            StillRequest(PhotoCodec.HEIF),
            onProgress = { progress += it },
        )
        assertEquals("public.heic", readImage(streamed.toByteArray()).type)
        assertEquals(streamed.size.toLong(), progress.last().bytesWritten)
        assertEquals(streamed.size.toLong(), progress.last().totalBytes)

        val temporary = capture.capture(MediaDestination.Temporary, StillRequest())
        val file = assertIs<MediaSource.File>(temporary.source).path.toPath()
        assertTrue(FileSystem.SYSTEM.exists(file))
        temporary.close()
        assertFalse(FileSystem.SYSTEM.exists(file), "closing a temporary picture deletes it")

        val added = capture.capture(MediaDestination.Library, StillRequest())
        val reference = assertIs<MediaSource.Library>(added.source).reference
        val item = photos.items.getValue(reference.value)
        assertFalse(item.video)
        assertTrue(item.path.endsWith(".jpg"), item.path)
        assertEquals(64, readImage(item.bytes).width)
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory), "the copy for Photos is gone")
    }

    @Test
    fun aBurstWritesEachPictureInTurn() = runTest {
        val output = FakePhotoOutput()
        val capture = IosStillCapture(output, { preview })

        val shots = capture.burst(directory.toString(), 3, StillRequest()).toList()

        assertEquals(listOf("burst-0.jpg", "burst-1.jpg", "burst-2.jpg"), shots.map { it.path.toPath().name })
        shots.forEach {
            assertEquals(MediaOrientation.ROTATE_90, it.orientation)
            val bytes = FileSystem.SYSTEM.read(it.path.toPath()) { readByteArray() }
            assertEquals(48, readImage(bytes).upright[0].size)
        }
        assertEquals(3, output.requests.size)
    }

    @Test
    fun avFoundationsPipelineWithoutACameraSaysWhyItCantTakeOne() = runTest {
        // A session with no camera in it, as the simulator has none: nothing is opened.
        val session = AVCaptureSession()
        val output = AvfPhotoOutput(session)
        assertTrue(output.isAdded)
        val capture = IosStillCapture(output, { preview })

        val unsupported = capture.unsupported(StillRequest())
        if (PhotoCodec.JPEG !in output.codecs) {
            assertEquals(IosCaptureFailure.Unsupported("JPEG pictures"), unsupported)
        }
        var result: PhotoResult? = null
        output.capture(PhotoSettings(PhotoCodec.JPEG, PhotoFlash.OFF, preview), { it }) { result = it }
        assertEquals(AVErrorSessionNotRunning, assertIs<PhotoResult.Failed>(result).code)
        output.release()
        assertTrue(session.outputs.isEmpty())
    }

    @Test
    fun imageIoWritesTheMetadataIntoACameraFileForIos13() {
        val image = quadrantImage(64, 48)
        val camera = encodeImage(image, PhotoCodec.JPEG, mapOf(PhotoKeys.orientation to NSNumber(int = 1)))
        CGImageRelease(image)
        val metadata = photoMetadata(
            mapOf(PhotoKeys.orientation to NSNumber(int = 8)), CaptureMetadata(location))

        val written = assertNotNull(withMetadata(camera.toNSData(), metadata)).toByteArray()

        val read = readImage(written)
        assertEquals("public.jpeg", read.type)
        assertEquals(8, (read.properties[PhotoKeys.orientation] as NSNumber).intValue)
        assertEquals(MediaOrientation.ROTATE_270, orientationOf(read.properties))
        assertEquals("S", (read.properties[PhotoKeys.gps] as Map<*, *>)[PhotoKeys.latitudeRef])
    }

    @Test
    fun gpsTimesAreUtcInExifsForm() {
        assertEquals("00:00:00.00", utcTime(0))
        assertEquals("1970:01:01", utcDate(0))
        assertEquals("08:13:20.12", utcTime(1_765_700_000_123))
        assertEquals("2025:12:14", utcDate(1_765_700_000_123))
        assertEquals("23:59:59.99", utcTime(-31_536_000_001))
        assertEquals("1968:12:31", utcDate(-31_536_000_001))
        assertEquals("2000:02:29", utcDate(951_868_799_990))
        val north = gpsProperties(GeoLocation(51.5, 0.12))
        assertEquals("N", north[PhotoKeys.latitudeRef])
        assertEquals("E", north[PhotoKeys.longitudeRef])
        assertFalse(PhotoKeys.altitude in north, "no altitude where it isn't known")
        assertFalse(PhotoKeys.timeStamp in north, "no time where it isn't known")
    }

    @Test
    fun orientationIsReadFromTheTagAndUprightWithoutOne() {
        assertEquals(MediaOrientation.NORMAL, orientationOf(emptyMap()))
        assertEquals(MediaOrientation.TRANSVERSE, orientationOf(mapOf(PhotoKeys.orientation to NSNumber(int = 7))))
        assertEquals(MediaOrientation.NORMAL, orientationOf(mapOf(PhotoKeys.orientation to NSNumber(int = 9))))
    }

    @Test
    fun theReturnedOrientationMatchesHowImageIoTurnsEachTag() {
        for (orientation in MediaOrientation.entries) {
            val image = quadrantImage(64, 48)
            val bytes = encodeImage(
                image, PhotoCodec.JPEG, mapOf(PhotoKeys.orientation to NSNumber(int = orientation.exifValue)))
            CGImageRelease(image)
            val read = readImage(bytes)
            assertEquals(orientation, orientationOf(read.properties))
            assertEquals(uprightCorners(orientation), corners(read.upright), "$orientation")
        }
    }

    /**
     * The quadrant image's corners once turned upright as [orientation] says: top left, top
     * right, bottom left, bottom right. Stored, they're red, green, white and blue.
     */
    private fun uprightCorners(orientation: MediaOrientation): List<String> = when (orientation) {
        MediaOrientation.NORMAL -> listOf("red", "green", "white", "blue")
        MediaOrientation.FLIP_HORIZONTAL -> listOf("green", "red", "blue", "white")
        MediaOrientation.ROTATE_180 -> listOf("blue", "white", "green", "red")
        MediaOrientation.FLIP_VERTICAL -> listOf("white", "blue", "red", "green")
        MediaOrientation.TRANSPOSE -> listOf("red", "white", "green", "blue")
        MediaOrientation.ROTATE_90 -> listOf("white", "red", "blue", "green")
        MediaOrientation.TRANSVERSE -> listOf("blue", "green", "white", "red")
        MediaOrientation.ROTATE_270 -> listOf("green", "blue", "red", "white")
    }
}
