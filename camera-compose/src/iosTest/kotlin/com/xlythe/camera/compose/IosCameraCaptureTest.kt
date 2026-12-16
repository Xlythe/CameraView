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
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationCoordinate2DMake
import platform.Foundation.NSDate
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

        val orientation = capture.takePicture(path, PictureOptions(flash = FlashMode.OFF), PictureFormat.JPEG)

        assertEquals(turned, photos.requests.single().orientation)
        val image = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
        assertEquals(32 to 24, image.width to image.height, "the middle quarter")
        // Landscape on a back camera's sensor, mirrored: EXIF's mirrored-only tag.
        assertEquals(MediaOrientation.FLIP_HORIZONTAL, orientation)
    }

    /**
     * Each format the camera writes reaches its photo pipeline: a PNG is its JPEG, cut to the
     * viewfinder and written again upright, with the JPEG's place; a RAW picture is the sensor's
     * whole frame, uncut.
     */
    @Test
    fun eachPictureFormatIsWrittenAsItSays() = runBlocking {
        val photos = FakePhotoOutput(
            codecs = setOf(PhotoCodec.JPEG, PhotoCodec.HEIF, PhotoCodec.RAW), width = 64, height = 48)
        val turned = CaptureOrientation(3, true)
        val capture = capture(photos, CaptureView(turned, Rect(0.25f, 0.25f, 0.75f, 0.75f), 0, true))
        val place = CaptureLocation.Given(GeoLocation(35.6586, 139.7454))
        val formats = withCapture(BASE, capture).pictureFormats
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.PNG])
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.RAW])
        assertEquals(Capability.NotImplemented, formats[PictureFormat.ULTRA_HDR])

        val png = (folder / "cut.png").toString()
        val orientation = capture.takePicture(png, PictureOptions(FlashMode.OFF, location = place), PictureFormat.PNG)
        assertEquals(PhotoCodec.JPEG, photos.requests.last().codec)
        val bytes = FileSystem.SYSTEM.read(png.toPath()) { readByteArray() }
        val image = readImage(bytes)
        assertEquals("public.png", image.type)
        assertEquals(32 to 24, image.width to image.height, "the middle quarter")
        assertEquals(MediaOrientation.NORMAL, orientation, "mirrored in its pixels, as the JPEG said")
        val exif = assertNotNull(ExifBlock.fromPicture(bytes))
        assertEquals(1L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
        assertTrue(exif.gps.isNotEmpty(), "the place it was taken")

        val heif = (folder / "cut.heic").toString()
        capture.takePicture(heif, PictureOptions(FlashMode.OFF), PictureFormat.HEIF)
        assertEquals(PhotoCodec.HEIF, photos.requests.last().codec)
        assertEquals("public.heic", readImage(FileSystem.SYSTEM.read(heif.toPath()) { readByteArray() }).type)

        val raw = (folder / "whole.dng").toString()
        capture.takePicture(raw, PictureOptions(FlashMode.OFF, location = place), PictureFormat.RAW)
        assertEquals(PhotoCodec.RAW, photos.requests.last().codec)
        val sensor = readImage(FileSystem.SYSTEM.read(raw.toPath()) { readByteArray() })
        assertEquals(64 to 48, sensor.width to sensor.height, "the sensor's whole frame")
        assertNotNull(sensor.properties[PhotoKeys.gps], "the place it was taken")
        Unit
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
            capture.takePicture(path, PictureOptions(flash = FlashMode.OFF, quality = quality), PictureFormat.JPEG)
            val image = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
            assertEquals(size, image.width to image.height, "$quality")
        }
    }

    /** Automatic flash on a camera without one takes the picture without it. */
    @Test
    fun automaticFlashWithoutAFlashTakesThePictureWithout() = runBlocking {
        val photos = FakePhotoOutput(flashModes = setOf(PhotoFlash.OFF))
        val capture = capture(photos, upright())
        capture.takePicture((folder / "auto.jpg").toString(), PictureOptions(flash = FlashMode.AUTO), PictureFormat.JPEG)
        assertEquals(PhotoFlash.OFF, photos.requests.single().flash)
        assertEquals(false, capture.canFlash)
    }

    /**
     * A picture says where it was taken as asked: where the device is, by default, nowhere, or
     * where the app says. Closing the camera stops following the device.
     */
    @Test
    fun aPictureSaysWhereItWasTakenAsAsked() = runBlocking {
        val device = object : DeviceLocation {
            /** Whether the camera closed it. */
            var closed = false

            override fun current(): GeoLocation = GeoLocation(48.8584, 2.2945, time = 0)

            override fun close() {
                closed = true
            }
        }
        val capture = IosCameraCapture(
            FakePhotoOutput(), { null }, { upright() },
            io = MediaIo(temporaryDirectory = folder), deviceLocation = device)

        fun latitudeOf(location: CaptureLocation): Double? {
            val path = (folder / "${location::class.simpleName}.jpg").toString()
            runBlocking { capture.takePicture(path, PictureOptions(FlashMode.OFF, location = location), PictureFormat.JPEG) }
            val image = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
            val gps = image.properties[PhotoKeys.gps] as Map<*, *>? ?: return null
            return (gps[PhotoKeys.latitude] as NSNumber).doubleValue
        }
        assertEquals(48.8584, latitudeOf(CaptureLocation.Device)!!, 1e-5)
        assertEquals(null, latitudeOf(CaptureLocation.None))
        assertEquals(
            35.6586, latitudeOf(CaptureLocation.Given(GeoLocation(35.6586, 139.7454)))!!, 1e-5)

        capture.close()
        assertTrue(device.closed)
    }

    /**
     * Core Location's fix is the shared location, with what it doesn't know, marked negative,
     * left unknown, and nothing where it has no position.
     */
    @Test
    fun aCoreLocationFixIsTheSharedLocation() {
        val fix = CLLocation(
            coordinate = CLLocationCoordinate2DMake(-33.8568, 151.2153),
            altitude = 12.5,
            horizontalAccuracy = 5.0,
            verticalAccuracy = 3.0,
            course = 90.0,
            speed = 1.5,
            timestamp = NSDate.dateWithTimeIntervalSince1970(1_765_700_000.0),
        )
        val location = assertNotNull(geoLocationOf(fix))
        assertEquals(-33.8568, location.latitude, 1e-9)
        assertEquals(151.2153, location.longitude, 1e-9)
        assertEquals(12.5, location.altitude)
        assertEquals(5f, location.accuracy)
        assertEquals(1.5f, location.speed)
        assertEquals(90f, location.bearing)
        assertEquals(1_765_700_000_000L, location.time)

        val unknowns = CLLocation(
            coordinate = CLLocationCoordinate2DMake(1.0, 2.0),
            altitude = 7.0,
            horizontalAccuracy = 5.0,
            verticalAccuracy = -1.0,
            course = -1.0,
            speed = -1.0,
            timestamp = NSDate(),
        )
        val partial = assertNotNull(geoLocationOf(unknowns))
        assertEquals(null, partial.altitude)
        assertEquals(null, partial.speed)
        assertEquals(null, partial.bearing)

        val nowhere = CLLocation(
            coordinate = CLLocationCoordinate2DMake(1.0, 2.0),
            altitude = 0.0,
            horizontalAccuracy = -1.0,
            verticalAccuracy = -1.0,
            course = -1.0,
            speed = -1.0,
            timestamp = NSDate(),
        )
        assertEquals(null, geoLocationOf(nowhere))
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

    /**
     * A bracket takes each picture once the camera's frames have its bias, as JPEGs without the
     * flash, then puts the session's compensation back; it's offered over the bias's range.
     */
    @Test
    fun aBracketTakesEachPictureAtItsBiasAndPutsTheCompensationBack() = runBlocking {
        val photos = FakePhotoOutput()
        val settings = FakeDeviceSettings(exposureBiases = -2f..2f)
        val capture = capture(photos, upright())
        val biases = Capability.Supported(SupportedRange(-2f..2f, 0f))
        val camera = BASE.copy(exposureCompensation = biases)
        assertEquals(Capability.NotImplemented, withCapture(camera, capture).exposureBracket)
        capture.exposure = settings
        assertEquals(biases, withCapture(camera, capture).exposureBracket)
        val directory = (folder / "bracket").toString()
        FileSystem.SYSTEM.createDirectory(directory.toPath())

        val takenAt = mutableListOf<String>()
        capture.takeExposureBracket(directory, listOf(-3f, 0f, 1f), PictureOptions(FlashMode.AUTO), 0.5f)
            .collect { picture ->
                assertTrue(FileSystem.SYSTEM.exists(picture.path.toPath()))
                takenAt += settings.calls.last()
            }

        assertEquals(listOf("bias -2.0", "bias 0.0", "bias 1.0"), takenAt)
        assertEquals(listOf("bias -2.0", "bias 0.0", "bias 1.0", "bias 0.5"), settings.calls)
        assertEquals(List(3) { PhotoCodec.JPEG to PhotoFlash.OFF }, photos.requests.map { it.codec to it.flash })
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
        /** A camera's capabilities before what it captures is added. */
        val BASE = CameraCapabilities(
            photo = Capability.NotImplemented,
            video = Capability.NotImplemented,
            audio = Capability.NotImplemented,
            zoomRatio = Capability.Unsupported,
            exposureCompensation = Capability.Unsupported,
        )

        /** A frame's length at 30 frames a second. */
        const val FRAME_NANOS = 1_000_000_000L / 30

        /** The frames' colour. */
        const val GREY = 0xFF808080.toInt()
    }
}
