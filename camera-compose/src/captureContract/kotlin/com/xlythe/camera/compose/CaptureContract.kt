package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An open camera of one platform's, on the shared session, for [CaptureContract] to capture with.
 * The platform's test makes it from its own cameras: camera-view's on Android, on the JVM or a
 * device, synthetic frames through AVFoundation's writer on iOS, GStreamer's test patterns on the
 * desktop.
 */
internal interface CaptureScene {
    /** The session, with the camera open. */
    val session: CameraSession

    /** What the open camera can do. */
    val capabilities: CameraCapabilities

    /** A path for a new file called [name], in a folder of the test's own. */
    fun file(name: String): String

    /** Lets the camera stream for [millis] milliseconds, as a capture records it. */
    suspend fun stream(millis: Long)

    /**
     * Whether a photo mode may run through the phone maker's own processing, which writes its
     * own EXIF, as a phone's camera through camera-view may. Everywhere else the library's own
     * processing runs them, and says so in EXIF.
     */
    val makerPhotoModes: Boolean
        get() = false
}

/**
 * What every platform's captures do through the shared session, the same on each: a test per
 * platform runs these on its own cameras, with Android's camera-view as the reference, on each of
 * its backends. Each capture is checked as a file an app would get, never through the platform's
 * own types. No picture fires the flash.
 */
abstract class CaptureContract {
    /**
     * Opens a camera on this platform's session, runs [test] on it, and closes everything: at once
     * where the platform's tests may wait, and as the result's promise settles in a browser,
     * whose one thread may not.
     */
    internal abstract fun withCamera(test: suspend CaptureScene.() -> Unit): TestResult

    /** A picture is a whole file of the platform's picture type, where the app said. */
    @Test
    fun aPictureIsAWholeFileWhereTheAppSays() = withCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.photo)
        val path = file("picture.jpg")
        val media = session.takePicture(MediaDestination.File(path), NO_FLASH)
        assertEquals(MimeType.JPEG, media.mimeType)
        assertEquals(path, assertIs<MediaSource.File>(media.source).path)
        val bytes = read(path)
        assertTrue(bytes.size > 4, "${bytes.size} bytes")
        assertEquals(0xFF, bytes[0].toInt() and 0xFF, "a JPEG's start")
        assertEquals(0xD8, bytes[1].toInt() and 0xFF, "a JPEG's start")
        assertEquals(0xD9, bytes.last().toInt() and 0xFF, "a JPEG's end")
    }

    /**
     * A motion photo is a JPEG with its clip after it, as Google's motion photos are: the reader
     * every platform's edits use finds the XMP, the container directory's lengths and the clip,
     * which is an MP4 with video and no sound, with the still inside it and some of the clip
     * either side of it.
     */
    @Test
    fun aMotionPhotoIsAJpegWithItsClipAfterIt() = withCamera {
        if (capabilities.motionPhoto !is Capability.Supported) return@withCamera
        session.setMotionPhoto(true)
        // Long enough for the clip to hold the moments before the shutter.
        stream(MOTION_LEAD_MILLIS)
        val path = file("motion.jpg")
        val media = session.takePicture(MediaDestination.File(path), NO_FLASH)
        assertEquals(MimeType.JPEG, media.mimeType)
        val bytes = read(path)
        val extras = PictureExtras.read(bytes)
        val clip = assertNotNull(extras.clip, "a clip")
        val xmp = assertNotNull(extras.xmp, "XMP")
        assertEquals("1", xmp.get(XmpPacket.NS_CAMERA, "MotionPhoto")?.trim())
        assertEquals(clip.presentationUs.toString(), xmp.get(XmpPacket.NS_CAMERA, "MotionPhotoPresentationTimestampUs")?.trim())
        val listed = xmp.directory()
        assertEquals("Primary", listed.first()["Semantic"])
        assertEquals("MotionPhoto", listed.last()["Semantic"])
        assertEquals(clip.mp4.size.toString(), listed.last()["Length"], "the clip's length")
        assertEquals(bytes.size - clip.mp4.size, clip.cutAt, "the clip ends the file")
        assertEquals(0xD9, bytes[clip.cutAt - 1].toInt() and 0xFF, "the JPEG ends where the clip starts")
        val movie = file("motion-clip.mp4")
        platformFileSystem.write(movie.toPath()) { write(clip.mp4) }
        assertMovie(movie)
        val info = assertNotNull(Mp4Info.read(movie), "an MP4")
        val video = assertNotNull(info.video, "a video track")
        assertNull(info.audio, "a silent clip")
        assertTrue(video.sampleCount >= MOTION_MIN_FRAMES, "${video.sampleCount} frames")
        assertTrue(
            clip.presentationUs in MOTION_SIDE_US..info.durationUs - MOTION_SIDE_US,
            "the still at ${clip.presentationUs} µs of ${info.durationUs}")
        println("CaptureContract motion photo: ${bytes.size} bytes, clip ${clip.mp4.size} bytes, " +
            "${info.durationUs} µs, ${video.sampleCount} frames ${video.storedWidth}x${video.storedHeight}, " +
            "still at ${clip.presentationUs} µs")
        session.setMotionPhoto(false)
    }

    /** A picture given up before it's written leaves nothing behind. */
    @Test
    fun aPictureGivenUpLeavesNothing() = withCamera {
        val path = file("given-up.jpg")
        coroutineScope {
            val taking = async(start = CoroutineStart.UNDISPATCHED) {
                session.takePicture(MediaDestination.File(path), NO_FLASH)
            }
            taking.cancel()
            runCatching { taking.await() }
        }
        stream(SETTLE_MILLIS)
        assertFalse(exists(path), "a file at $path")
    }

    /** A burst writes each of its pictures, each a whole file. */
    @Test
    fun aBurstWritesEachPicture() = withCamera {
        if (capabilities.burst !is Capability.Supported) return@withCamera
        val pictures = session.takeBurst(3, { MediaDestination.File(file("burst-$it.jpg")) }, NO_FLASH)
            .toList()
        assertEquals(3, pictures.size)
        val paths = pictures.map { assertIs<MediaSource.File>(it.source).path }
        assertEquals(3, paths.toSet().size, "three files: $paths")
        paths.forEach { path -> assertEquals(0xD9, read(path).last().toInt() and 0xFF, path) }
    }

    /**
     * Each photo mode that merges a burst takes one picture, of an ordinary picture's size, which
     * says in EXIF that it was processed, and night's that it's a night scene; while a mode is on,
     * the camera records nothing.
     */
    @Test
    fun eachMergingPhotoModeTakesOneProcessedPicture() = withCamera {
        val known = photoModesKnown()
        val modes = listOf(PhotoMode.NIGHT, PhotoMode.HDR, PhotoMode.AUTO)
            .filter { known.photoModes[it] is Capability.Supported }
        if (modes.isEmpty()) return@withCamera
        val ordinary = file("ordinary.jpg")
        session.takePicture(MediaDestination.File(ordinary), NO_FLASH)
        val size = assertNotNull(jpegSizeOf(read(ordinary)), "the size of $ordinary")
        for (mode in modes) {
            session.setPhotoMode(mode)
            val now = assertIs<CameraSessionState.Open>(session.state.value).capabilities
            assertEquals(Capability.Unavailable(UnavailableReason.Combination), now.video)
            val path = file("mode-$mode.jpg")
            val media = session.takePicture(MediaDestination.File(path), NO_FLASH)
            assertEquals(MimeType.JPEG, media.mimeType)
            val bytes = read(path)
            assertEquals(0xD9, bytes.last().toInt() and 0xFF, "a whole JPEG in $mode")
            assertEquals(size, jpegSizeOf(bytes), "$mode's picture is an ordinary picture's size")
            if (!makerPhotoModes) {
                assertEquals(CUSTOM_PROCESS, exifShortOf(bytes, CUSTOM_RENDERED), "$mode says it's processed")
                if (mode == PhotoMode.NIGHT) {
                    assertEquals(SCENE_NIGHT, exifShortOf(bytes, SCENE_CAPTURE_TYPE), "a night scene")
                }
            }
        }
        session.setPhotoMode(null)
        val after = assertIs<CameraSessionState.Open>(session.state.value).capabilities
        assertEquals(known.video, after.video)
    }

    /**
     * Face retouch and background blur each take one whole picture of an ordinary picture's size,
     * whether or not there's a face or a person in the scene.
     */
    @Test
    fun eachSinglePictureModeTakesAWholePicture() = withCamera {
        val known = photoModesKnown()
        val modes = listOf(PhotoMode.FACE_RETOUCH, PhotoMode.BACKGROUND_BLUR)
            .filter { known.photoModes[it] is Capability.Supported }
        if (modes.isEmpty()) return@withCamera
        val ordinary = file("ordinary.jpg")
        session.takePicture(MediaDestination.File(ordinary), NO_FLASH)
        val size = assertNotNull(jpegSizeOf(read(ordinary)), "the size of $ordinary")
        for (mode in modes) {
            session.setPhotoMode(mode)
            val path = file("mode-$mode.jpg")
            val media = session.takePicture(MediaDestination.File(path), NO_FLASH)
            assertEquals(MimeType.JPEG, media.mimeType)
            val bytes = read(path)
            assertEquals(0xD9, bytes.last().toInt() and 0xFF, "a whole JPEG in $mode")
            assertEquals(size, jpegSizeOf(bytes), "$mode's picture is an ordinary picture's size")
        }
        session.setPhotoMode(null)
    }

    /**
     * The open camera's capabilities once it has said which photo modes it takes, which a phone
     * can take a moment to.
     */
    private suspend fun CaptureScene.photoModesKnown(): CameraCapabilities {
        val pending = Capability.Unavailable(UnavailableReason.Pending)
        repeat((PHOTO_MODES_MILLIS / STEP_MILLIS).toInt()) {
            val now = assertIs<CameraSessionState.Open>(session.state.value).capabilities
            if (pending !in now.photoModes.values) return now
            stream(STEP_MILLIS)
        }
        throw AssertionError("The camera never said which photo modes it takes")
    }

    /** A recording is a whole movie file of the platform's video type once it's stopped. */
    @Test
    fun aRecordingIsAWholeMovieOnceStopped() = withCamera {
        assertIs<Capability.Supported<Unit>>(capabilities.video)
        val path = file("recording.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = false))
        assertEquals(RecordingState.RECORDING, recording.state.value)
        stream(RECORD_MILLIS)
        val media = recording.stop()
        assertEquals(RecordingState.ENDED, recording.state.value)
        assertTrue(media.mimeType == MimeType.MP4 || media.mimeType == MimeType.QUICKTIME)
        assertMovie(path)
    }

    /** A recording with sound is a whole movie too, where the camera records sound. */
    @Test
    fun aRecordingWithSoundIsAWholeMovie() = withCamera {
        if (capabilities.audio !is Capability.Supported) return@withCamera
        val path = file("sound.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = true))
        stream(RECORD_MILLIS)
        recording.stop()
        assertMovie(path)
    }

    /** A paused recording records again once resumed, into the same file. */
    @Test
    fun aPausedRecordingResumesIntoTheSameFile() = withCamera {
        if (capabilities.pause !is Capability.Supported) return@withCamera
        val path = file("paused.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = false))
        stream(RECORD_MILLIS / 2)
        recording.pause()
        assertEquals(RecordingState.PAUSED, recording.state.value)
        stream(RECORD_MILLIS / 2)
        recording.resume()
        assertEquals(RecordingState.RECORDING, recording.state.value)
        stream(RECORD_MILLIS / 2)
        recording.stop()
        assertMovie(path)
    }

    /** A cancelled recording leaves nothing behind. */
    @Test
    fun aCancelledRecordingLeavesNothing() = withCamera {
        val path = file("cancelled.video")
        val recording = session.startRecording(
            MediaDestination.File(path), RecordingOptions(audio = false))
        stream(RECORD_MILLIS / 2)
        recording.cancel()
        assertEquals(
            CaptureFailure.Cancelled, assertFailsWith<CaptureException> { recording.await() }.failure)
        stream(SETTLE_MILLIS)
        assertFalse(exists(path), "a file at $path")
    }

    /**
     * A picture says where it was taken in its EXIF GPS fields where the app gives the place, and
     * nothing of it where the app says nowhere.
     */
    @Test
    fun aPictureSaysWhereItWasTaken() = withCamera {
        val there = file("there.jpg")
        session.takePicture(
            MediaDestination.File(there),
            PictureOptions(FlashMode.OFF, location = CaptureLocation.Given(PLACE)))
        val (latitude, longitude) = assertNotNull(gpsOf(read(there)), "GPS fields in $there")
        assertEquals(PLACE.latitude, latitude, DEGREES)
        assertEquals(PLACE.longitude, longitude, DEGREES)

        val nowhere = file("nowhere.jpg")
        session.takePicture(
            MediaDestination.File(nowhere),
            PictureOptions(FlashMode.OFF, location = CaptureLocation.None))
        assertNull(gpsOf(read(nowhere)), "GPS fields in $nowhere")
    }

    /** A recording says where it was recorded, as ISO 6709, where the app gives the place. */
    @Test
    fun aRecordingSaysWhereItWasRecorded() = withCamera {
        val path = file("there.video")
        val recording = session.startRecording(
            MediaDestination.File(path),
            RecordingOptions(audio = false, location = CaptureLocation.Given(PLACE)))
        stream(RECORD_MILLIS)
        recording.stop()
        assertMovie(path)
        val (latitude, longitude) = assertNotNull(iso6709Of(read(path)), "a location in $path")
        assertEquals(PLACE.latitude, latitude, DEGREES)
        assertEquals(PLACE.longitude, longitude, DEGREES)
    }

    /** A recording ends by itself at its limit, keeping what it recorded. */
    @Test
    fun aRecordingEndsByItselfAtItsLimit() = withCamera {
        val path = file("limited.video")
        val recording = session.startRecording(
            MediaDestination.File(path),
            RecordingOptions(audio = false, maxDuration = 1.seconds))
        val media = coroutineScope {
            val ended = async { recording.await() }
            withTimeout(LIMIT_TIMEOUT) {
                while (!ended.isCompleted) stream(STEP_MILLIS)
            }
            ended.await()
        }
        assertEquals(path, assertIs<MediaSource.File>(media.source).path)
        assertEquals(RecordingState.ENDED, recording.state.first())
        assertMovie(path)
    }

    private companion object {
        /** Every picture's options: none fires the flash. */
        val NO_FLASH = PictureOptions(FlashMode.OFF)

        /** Where the tagged captures were taken: south and east, so the signs are checked. */
        val PLACE = GeoLocation(
            -33.8568, 151.2153, altitude = 12.5, accuracy = 4f, time = 1_765_700_000_000L)

        /**
         * How near the read place must be, in degrees: about 10 m, more than any container
         * rounds it by. ISO 6709 is written to a ten-thousandth of a degree.
         */
        const val DEGREES = 1e-4

        /** How long a recording records before it's stopped. */
        const val RECORD_MILLIS = 1_500L

        /** How long the camera streams with motion photos on before one is taken. */
        const val MOTION_LEAD_MILLIS = 2_000L

        /** The least of a motion photo's clip either side of its still, in microseconds. */
        const val MOTION_SIDE_US = 250_000L

        /** The fewest frames a motion photo's clip holds. */
        const val MOTION_MIN_FRAMES = 10L

        /** How long a capture given up has to leave nothing. */
        const val SETTLE_MILLIS = 500L

        /** How long each step of streaming is while a test waits for a recording to end. */
        const val STEP_MILLIS = 100L

        /** How long a camera has to say which photo modes it takes. */
        const val PHOTO_MODES_MILLIS = 10_000L

        /** How long a limited recording may take to end by itself. */
        val LIMIT_TIMEOUT = 10.seconds

        /** Whether there's a file at [path]. */
        fun exists(path: String): Boolean = platformFileSystem.exists(path.toPath())

        /** The bytes of the file at [path]. */
        fun read(path: String): ByteArray = platformFileSystem.read(path.toPath()) { readByteArray() }

        /** Says the file at [path] is a whole ISO movie, MP4 or QuickTime, that says its type. */
        fun assertMovie(path: String) {
            val bytes = read(path)
            assertTrue(bytes.size > 1_000, "${bytes.size} bytes at $path")
            assertEquals("ftyp", bytes.copyOfRange(4, 8).decodeToString(), "a movie's first box")
            assertTrue(bytes.contains("moov"), "a movie's index at $path")
        }

        /**
         * The latitude and longitude [jpeg]'s EXIF GPS fields give, or null where it has none:
         * the APP1 segment's TIFF, either byte order, IFD0's GPS pointer, and its degrees,
         * minutes and seconds.
         */
        fun gpsOf(jpeg: ByteArray): Pair<Double, Double>? {
            val tiff = exifOf(jpeg) ?: return null
            val little = tiff[0] == 'I'.code.toByte()
            fun u8(at: Int) = tiff[at].toInt() and 0xFF
            fun u16(at: Int) = if (little) u8(at) or (u8(at + 1) shl 8) else (u8(at) shl 8) or u8(at + 1)
            fun u32(at: Int): Long = if (little) {
                u16(at).toLong() or (u16(at + 2).toLong() shl 16)
            } else {
                (u16(at).toLong() shl 16) or u16(at + 2).toLong()
            }
            // Where the entry for [tag] is in the IFD at [ifd], or null.
            fun entry(ifd: Int, tag: Int): Int? =
                (0 until u16(ifd)).map { ifd + 2 + it * 12 }.firstOrNull { u16(it) == tag }
            fun rational(at: Int): Double = u32(at).toDouble() / u32(at + 4).toDouble()
            fun degrees(gps: Int, refTag: Int, tag: Int, negative: Char): Double? {
                val ref = entry(gps, refTag) ?: return null
                val value = entry(gps, tag) ?: return null
                val at = u32(value + 8).toInt()
                val magnitude = rational(at) + rational(at + 8) / 60 + rational(at + 16) / 3600
                return if (u8(ref + 8).toChar() == negative) -magnitude else magnitude
            }
            val pointer = entry(u32(4).toInt(), GPS_IFD) ?: return null
            val gps = u32(pointer + 8).toInt()
            val latitude = degrees(gps, 1, 2, 'S') ?: return null
            val longitude = degrees(gps, 3, 4, 'W') ?: return null
            return latitude to longitude
        }

        /**
         * The value of the SHORT field [tag] in [jpeg]'s EXIF IFD, or null where it has none.
         */
        fun exifShortOf(jpeg: ByteArray, tag: Int): Int? {
            val tiff = exifOf(jpeg) ?: return null
            val little = tiff[0] == 'I'.code.toByte()
            fun u8(at: Int) = tiff[at].toInt() and 0xFF
            fun u16(at: Int) = if (little) u8(at) or (u8(at + 1) shl 8) else (u8(at) shl 8) or u8(at + 1)
            fun u32(at: Int): Int = if (little) u16(at) or (u16(at + 2) shl 16) else (u16(at) shl 16) or u16(at + 2)
            fun entry(ifd: Int, wanted: Int): Int? =
                (0 until u16(ifd)).map { ifd + 2 + it * 12 }.firstOrNull { u16(it) == wanted }
            val pointer = entry(u32(4), EXIF_IFD) ?: return null
            val field = entry(u32(pointer + 8), tag) ?: return null
            return u16(field + 8)
        }

        /** The width and height [jpeg]'s frame header gives, or null where it has none. */
        fun jpegSizeOf(jpeg: ByteArray): Pair<Int, Int>? {
            var at = 2
            while (at + 9 <= jpeg.size && jpeg[at] == 0xFF.toByte()) {
                val marker = jpeg[at + 1].toInt() and 0xFF
                val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
                // Every start of frame but the define-huffman, arithmetic-coding and restart ones.
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    val height = ((jpeg[at + 5].toInt() and 0xFF) shl 8) or (jpeg[at + 6].toInt() and 0xFF)
                    val width = ((jpeg[at + 7].toInt() and 0xFF) shl 8) or (jpeg[at + 8].toInt() and 0xFF)
                    return width to height
                }
                at += 2 + length
            }
            return null
        }

        /** The TIFF structure of [jpeg]'s EXIF, or null where it has none. */
        fun exifOf(jpeg: ByteArray): ByteArray? {
            var at = 2
            while (at + 4 <= jpeg.size && jpeg[at] == 0xFF.toByte()) {
                val marker = jpeg[at + 1].toInt() and 0xFF
                // The image data starts here, after every metadata segment.
                if (marker == START_OF_SCAN) return null
                val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
                if (marker == APP1 && jpeg.copyOfRange(at + 4, at + 10).contentEquals(EXIF_HEADER)) {
                    return jpeg.copyOfRange(at + 10, at + 2 + length)
                }
                at += 2 + length
            }
            return null
        }

        /**
         * The latitude and longitude of the ISO 6709 location in [movie], however its container
         * keeps it (QuickTime user data or metadata), or null where it has none.
         */
        fun iso6709Of(movie: ByteArray): Pair<Double, Double>? {
            val text = CharArray(movie.size) { (movie[it].toInt() and 0xFF).toChar() }.concatToString()
            val match = ISO_6709.find(text) ?: return null
            return match.groupValues[1].toDouble() to match.groupValues[2].toDouble()
        }

        /** ISO 6709's degrees: latitude, longitude, an altitude perhaps, and a slash. */
        val ISO_6709 = Regex("""([+-]\d{2}\.\d+)([+-]\d{3}\.\d+)(?:[+-]\d+(?:\.\d+)?)?/""")

        /** EXIF's GPSInfo tag, in IFD0: where the GPS IFD is. */
        const val GPS_IFD = 0x8825

        /** IFD0's pointer to the EXIF IFD. */
        const val EXIF_IFD = 0x8769

        /** EXIF's field for a picture processed after it was taken. */
        const val CUSTOM_RENDERED = 0xA401

        /** EXIF's field for the kind of scene a picture was taken as. */
        const val SCENE_CAPTURE_TYPE = 0xA406

        /** [CUSTOM_RENDERED]'s value for a processed picture. */
        const val CUSTOM_PROCESS = 1

        /** [SCENE_CAPTURE_TYPE]'s value for a night scene. */
        const val SCENE_NIGHT = 3

        /** JPEG's APP1 marker, which EXIF uses. */
        const val APP1 = 0xE1

        /** JPEG's start of scan marker. */
        const val START_OF_SCAN = 0xDA

        /** What starts an APP1 segment's EXIF. */
        val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)

        /** Whether these bytes hold [text], as ASCII. */
        fun ByteArray.contains(text: String): Boolean {
            val needle = text.encodeToByteArray()
            return (0..size - needle.size).any { start ->
                needle.indices.all { this[start + it] == needle[it] }
            }
        }
    }
}
