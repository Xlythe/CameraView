package com.xlythe.camera.compose

import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.web.BytesJs
import com.xlythe.camera.compose.web.WebCameraProvider
import com.xlythe.camera.compose.web.WebVideoPlayer
import com.xlythe.camera.compose.web.toBytesJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The browser's cameras through the shared API, in a browser Karma starts with a fake camera and
 * microphone it grants without asking: listing, asking, opening, pictures and recordings.
 */
class WebCameraSessionTest {
    /** The permission is granted by asking, and the cameras are named once it is. */
    @Test
    fun askingGrantsTheCameraAndNamesTheCameras() = onPage { session ->
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
        val cameras = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
        assertTrue(cameras.all { it.lenses.isNotEmpty() })
    }

    /** A camera opens at the size it streams, and can take pictures and record. */
    @Test
    fun aCameraOpens() = onPage { session ->
        val open = opened(session)
        assertTrue(open.format.resolution.width > 0 && open.format.resolution.height > 0)
        assertIs<Capability.Supported<Unit>>(open.capabilities.photo)
        assertIs<Capability.Supported<Unit>>(open.capabilities.video)
        assertEquals(Capability.Unsupported, open.capabilities.pictureFormats[PictureFormat.RAW])
    }

    /** A picture is a JPEG of the whole frame, upright, where no viewfinder crops it. */
    @Test
    fun aPictureIsAJpegOfTheFrame() = onPage { session ->
        val open = opened(session)
        val media = session.takePicture(MediaDestination.Memory, PictureOptions(quality = CaptureQuality.MAX))
        val bytes = assertIs<MediaSource.Memory>(media.source).bytes
        assertEquals(MimeType.JPEG, media.mimeType)
        assertEquals(MediaOrientation.NORMAL, media.orientation)
        assertContentEquals(byteArrayOf(-1, -40), bytes.copyOf(2))
        val picture = WebPictures.decodePicture(bytes, MimeType.JPEG)
        assertEquals(open.format.resolution.width, picture.width)
        assertEquals(open.format.resolution.height, picture.height)
    }

    /** A PNG is a PNG, and a lower quality has fewer lines. */
    @Test
    fun aPngAtLowQualityHasItsLines() = onPage { session ->
        val open = opened(session)
        session.setPictureFormat(PictureFormat.PNG)
        val media = session.takePicture(MediaDestination.Memory, PictureOptions(quality = CaptureQuality.LOW))
        val bytes = assertIs<MediaSource.Memory>(media.source).bytes
        assertEquals(MimeType.PNG, media.mimeType)
        val picture = WebPictures.decodePicture(bytes, MimeType.PNG)
        val shorter = minOf(open.format.resolution.width, open.format.resolution.height)
        assertEquals(minOf(shorter, 480), minOf(picture.width, picture.height))
    }

    /**
     * A recording with a pause in it is a file the browser plays, of the frame's size, as long
     * as it recorded and no longer: the pause is left out.
     */
    @Test
    fun aRecordingPausesAndPlays() = onPage { session ->
        val open = opened(session)
        val recording = session.startRecording(
            MediaDestination.Temporary, RecordingOptions(audio = false, quality = CaptureQuality.MAX))
        delay(1500.milliseconds)
        recording.pause()
        assertEquals(RecordingState.PAUSED, recording.state.value)
        delay(1500.milliseconds)
        recording.resume()
        delay(1000.milliseconds)
        val media = recording.stop()
        media.use {
            val path = assertIs<MediaSource.File>(media.source).path
            val bytes = platformFileSystem.read(path.toPath()) { readByteArray() }
            assertTrue(bytes.size > 1000, "${bytes.size} bytes")
            assertTrue(isWebm(bytes) || isMp4(bytes), "a WebM or MP4 file: ${bytes.copyOf(12).toList()}")
            assertEquals(if (isMp4(bytes)) MimeType.MP4 else MimeType("video/webm"), media.mimeType)
            val ready = played(path)
            assertEquals(IntSize(open.format.resolution.width, open.format.resolution.height), ready.size)
            // 2.5 s recorded, the 1.5 s pause left out, give or take a part of the file.
            assertTrue(ready.duration in 1.8.seconds..3.4.seconds, "lasts ${ready.duration}")
        }
    }

    /**
     * A recording with sound records once the microphone is granted, and the browser's own
     * decoder plays its sound back for as long as it recorded.
     */
    @Test
    fun aRecordingTakesSound() = onPage { session ->
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.MICROPHONE))
        val open = opened(session)
        assertIs<Capability.Supported<Unit>>(open.capabilities.audio)
        val asked = TimeSource.Monotonic.markNow()
        val recording = session.startRecording(MediaDestination.Memory, RecordingOptions(audio = true))
        val started = "started in ${asked.elapsedNow().inWholeMilliseconds} ms"
        // Long enough for a test machine's sound to start, which takes some 2 s on CI's.
        delay(SOUND_RECORDING_SECONDS.seconds)
        val media = recording.stop()
        val bytes = assertIs<MediaSource.Memory>(media.source).bytes
        assertTrue(bytes.size > 1000)
        val decoded = heardSeconds(bytes.toBytesJs()).await<JsAny>()
        val heard = (decoded as? JsNumber)?.toDouble() ?: fail("the sound decodes: $decoded, ${soundIn(bytes)}, $started; ${browserSound()}")
        println("web-session sound: ${bytes.size} bytes, $heard s heard of ${soundIn(bytes)}, $started; ${browserSound()}")
        assertTrue(heard in 1.0..SOUND_RECORDING_SECONDS + 0.5, "the sound lasts as the recording did, from when it started: $heard s")
    }

    /**
     * A recording starts at once and keeps its video from then on, whether it has no sound or
     * its sound never comes, as where a loaded machine's audio hasn't started: it waits for
     * neither, and sound that comes late joins late.
     */
    @Test
    fun aRecordingKeepsItsVideoWhileItsSoundIsLateOrNone() = onPage { session ->
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.MICROPHONE))
        opened(session)
        for (audio in listOf(false, true)) {
            val stalled = stallSound()
            try {
                val asked = TimeSource.Monotonic.markNow()
                val recording = session.startRecording(MediaDestination.Temporary, RecordingOptions(audio = audio))
                val startMillis = asked.elapsedNow().inWholeMilliseconds
                delay(2.seconds)
                // Up to the stop asked for: the frames end there, while the file takes a while more.
                val recordedUs = asked.elapsedNow().inWholeMicroseconds
                val stopped = recording.stop()
                val path = assertIs<MediaSource.File>(stopped.source).path
                val info = assertNotNull(Mp4Info.read(path), "with sound $audio")
                platformFileSystem.delete(path.toPath())
                val videoUs = assertNotNull(info.video, "with sound $audio").let { it.duration * 1_000_000 / it.timescale }
                println("web-session stalled sound $audio: started in $startMillis ms, $videoUs µs of video of $recordedUs µs, sound ${info.audio?.sampleCount}")
                assertTrue(startMillis < START_MILLIS, "with sound $audio, started in $startMillis ms")
                // From when it was asked for to when it stopped, give or take the camera's latency.
                assertTrue(videoUs >= recordedUs - 500_000, "with sound $audio, $videoUs µs of video of $recordedUs µs")
                assertEquals(null, info.audio?.takeIf { it.sampleCount > 0 }, "with sound $audio, no sound came")
            } finally {
                restoreSound(stalled)
            }
        }
    }

    /** A cancelled recording leaves no file. */
    @Test
    fun aCancelledRecordingLeavesNoFile() = onPage { session ->
        opened(session)
        val before = platformFileSystem.list(platformTemporaryDirectory).toSet()
        val recording = session.startRecording(MediaDestination.Temporary, RecordingOptions(audio = false))
        delay(1000.milliseconds)
        recording.cancel()
        assertFailsWith<CaptureException> { recording.await() }
        assertEquals(before, platformFileSystem.list(platformTemporaryDirectory).toSet())
    }

    /** Each camera opens in turn, as switching between them does. */
    @Test
    fun eachCameraOpensInTurn() = onPage { session ->
        session.requestPermission(Permission.CAMERA)
        val cameras = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
        for (camera in cameras + cameras.first()) {
            assertIs<CameraSessionState.Open>(session.open(camera.id), "${camera.name}")
            assertIs<MediaSource.Memory>(session.takePicture(MediaDestination.Memory).source)
        }
    }

    /** Opens the first camera, asking for it first. */
    /**
     * A place the app gives is the picture's EXIF location; the device's own is left out where
     * the page may not read it without asking, as Karma's browsers may not. WebKit's canvas
     * writes an EXIF block of its own into each JPEG, so it's the GPS fields that are checked.
     */
    @Test
    fun aPictureSaysWhereItWasTaken() = onPage { session ->
        opened(session)
        val place = GeoLocation(-33.8568, 151.2153, altitude = 12.5, time = 1_765_700_000_000L)
        val given = session.takePicture(
            MediaDestination.Memory, PictureOptions(location = CaptureLocation.Given(place)))
        val bytes = assertIs<MediaSource.Memory>(given.source).bytes
        assertContentEquals(ExifBlock.empty().located(place), ExifBlock.tiffIn(bytes))
        val device = session.takePicture(MediaDestination.Memory, PictureOptions(location = CaptureLocation.Device))
        val tiff = ExifBlock.tiffIn(assertIs<MediaSource.Memory>(device.source).bytes)
        assertEquals(emptyList(), tiff?.let { ExifBlock.read(it) }?.gps.orEmpty())
    }

    /** A burst is as many pictures as asked for, each a JPEG of the frame. */
    @Test
    fun aBurstTakesEachPicture() = onPage { session ->
        opened(session)
        val pictures = session.takeBurst(3, { MediaDestination.Memory }).toList()
        assertEquals(3, pictures.size)
        for (picture in pictures) {
            assertContentEquals(byteArrayOf(-1, -40), assertIs<MediaSource.Memory>(picture.source).bytes.copyOf(2))
        }
    }

    /**
     * Each control is what the camera's track lists: set and read back where it has it, as
     * Chrome's fake camera has a focus distance and an exposure time, and unsupported where it
     * hasn't, as Firefox's has neither. None is left unimplemented.
     */
    @Test
    fun theControlsAreTheTracks() = onPage { session ->
        val capabilities = opened(session).capabilities
        val controls = mapOf(
            "zoomRatio" to capabilities.zoomRatio,
            "exposureCompensation" to capabilities.exposureCompensation,
            "focusPoint" to capabilities.focusPoint,
            "meteringPoint" to capabilities.meteringPoint,
            "focusLock" to capabilities.focusLock,
            "exposureLock" to capabilities.exposureLock,
            "torch" to capabilities.torch,
            "flash" to capabilities.flash,
            "lensSelection" to capabilities.lensSelection,
            "iso" to capabilities.iso,
            "exposureTime" to capabilities.exposureTime,
            "focusDistance" to capabilities.focusDistance,
            "colorTemperature" to capabilities.colorTemperature,
            "exposureBracket" to capabilities.exposureBracket,
            "burst" to capabilities.burst,
            "snapshot" to capabilities.snapshot,
            "ar" to capabilities.ar,
            "arDepth" to capabilities.arDepth,
        ) + capabilities.stabilization.mapKeys { it.key.name } + capabilities.dynamicRanges.mapKeys { it.key.name }
        assertEquals(emptyList(), controls.filterValues { it == Capability.NotImplemented }.keys.toList())

        when (val focus = capabilities.focusDistance) {
            is Capability.Supported -> {
                val distances = focus.value.distances.range
                assertEquals(distances.start, session.setFocusDistance(distances.start)!!, distances.start / 100)
                assertEquals(distances.endInclusive, session.setFocusDistance(distances.endInclusive)!!, distances.endInclusive / 100)
                session.setFocusLocked(true)
                session.setFocusLocked(false)
                assertEquals(null, session.setFocusDistance(null))
            }
            else -> assertEquals(
                ControlFailure.Unsupported,
                assertFailsWith<ControlException> { session.setFocusDistance(0f) }.failure)
        }
        when (val times = capabilities.exposureTime) {
            is Capability.Supported -> {
                val range = times.value.range
                assertEquals(range.endInclusive, session.setExposureTime(range.endInclusive)!!, range.endInclusive / 100)
                assertEquals(range.start, session.setExposureTime(range.start)!!, range.start / 100)
                assertEquals(null, session.setExposureTime(null))
                session.setExposureLocked(true)
                session.setExposureLocked(false)
            }
            else -> assertEquals(
                ControlFailure.Unsupported,
                assertFailsWith<ControlException> { session.setExposureTime(0.01f) }.failure)
        }
        if (capabilities.zoomRatio !is Capability.Supported) {
            assertEquals(
                ControlFailure.Unsupported,
                assertFailsWith<ControlException> { session.setZoomRatio(2f) }.failure)
        }
        if (capabilities.torch !is Capability.Supported) {
            assertEquals(
                ControlFailure.Unsupported,
                assertFailsWith<ControlException> { session.setTorchEnabled(true) }.failure)
        }
    }

    /**
     * The camera's frames are analyzed at the size asked for, in either layout, each later than
     * the last; BGRA frames are opaque, and a YUV frame's planes are 4:2:0.
     */
    @Test
    fun framesAreAnalyzedAtTheSizeAskedFor() = onPage { session ->
        val open = opened(session)
        val stream = open.format.resolution
        val (width, height) = FramePixels.fitted(stream.width, stream.height, 320)
        for (format in FrameFormat.entries) {
            val times = mutableListOf<Long>()
            var opaque = true
            val stopped = assertFailsWith<Enough> {
                withTimeout(30.seconds) {
                    session.analyzeFrames(FrameOptions(format = format, maxDimension = 320)) { frame ->
                        assertEquals(width to height, frame.width to frame.height)
                        assertEquals(format, frame.format)
                        times += frame.timestampNanos
                        val first = ByteArray(frame.planes[0].size)
                        frame.planes[0].copyTo(first)
                        when (format) {
                            FrameFormat.BGRA_8888 -> {
                                assertEquals(width * height * 4, first.size)
                                opaque = opaque && (3 until first.size step 4).all { first[it] == (-1).toByte() }
                            }
                            FrameFormat.YUV_420 -> {
                                assertEquals(3, frame.planes.size)
                                assertEquals(width * height, first.size)
                                assertEquals(((width + 1) / 2) * ((height + 1) / 2), frame.planes[1].size)
                            }
                        }
                        if (times.size == 5) throw Enough()
                    }
                }
            }
            assertIs<Enough>(stopped)
            assertTrue(opaque, "BGRA frames are opaque")
            assertEquals(times.sorted().distinct(), times, "each frame is later than the last")
        }
    }

    /**
     * The microphone streams 20 ms chunks at the audio context's rate, one after another in
     * time, and stops when the stream does.
     */
    @Test
    fun theMicrophoneStreams() = onPage { session ->
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.MICROPHONE))
        val chunks = mutableListOf<AudioChunk>()
        val transport = AudioTransport { chunk ->
            chunks += chunk
            if (chunks.size == 10) throw Enough()
        }
        assertFailsWith<Enough> { withTimeout(30.seconds) { session.streamAudio(transport) } }
        for (chunk in chunks) {
            assertTrue(chunk.sampleRate >= 8_000, "a real rate: ${chunk.sampleRate}")
            assertTrue(chunk.channelCount in 1..2)
            assertEquals(chunk.sampleRate * chunk.channelCount * AudioChunk.CHUNK_MILLIS / 1000, chunk.samples.size)
        }
        val times = chunks.map { it.timestampNanos }
        assertEquals(times.sorted().distinct(), times, "each chunk is later than the last")
    }

    /** What stops an analysis once it has seen enough. */
    private class Enough : Exception()

    private suspend fun opened(session: CameraSession): CameraSessionState.Open {
        assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
        val camera = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }.first()
        return assertIs<CameraSessionState.Open>(session.open(camera.id))
    }

    /** What the browser says of the video at [path] once it's ready to play. */
    private suspend fun played(path: String): VideoEvent.Ready {
        val ready = CompletableDeferred<VideoEvent>()
        val player = WebVideoPlayer(path) { event -> if (event !is VideoEvent.Playing) ready.complete(event) }
        try {
            return assertIs<VideoEvent.Ready>(withTimeout(10.seconds) { ready.await() })
        } finally {
            player.close()
        }
    }

    /** Runs [test] on a session of the browser's cameras, on the page's own clock. */
    private fun onPage(test: suspend (CameraSession) -> Unit) = runTest(timeout = 90.seconds) {
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider = WebCameraProvider(scope)
            val session = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            try {
                test(session)
            } finally {
                session.close()
                scope.cancel()
            }
        }
    }

    private companion object {
        /** How long a recording may take to start, its encoders made. */
        const val START_MILLIS = 1_500L

        /** How long the recording with sound lasts. */
        const val SOUND_RECORDING_SECONDS = 5

        /** Whether [bytes] start as a WebM file does, with EBML's header. */
        fun isWebm(bytes: ByteArray) = bytes.size > 4 &&
            bytes.copyOf(4).contentEquals(byteArrayOf(0x1A, 0x45, -33, -93))

        /** Whether [bytes] start as an MP4 file does, with its ftyp box. */
        fun isMp4(bytes: ByteArray) = bytes.size > 8 && bytes.copyOfRange(4, 8).decodeToString() == "ftyp"
    }
}

/**
 * What the recording [bytes] holds of sound, as the module's own reader finds it, for a failure
 * to say.
 */
private fun soundIn(bytes: ByteArray): String {
    val path = platformTemporaryDirectory / "sound-check.mp4"
    platformFileSystem.write(path) { write(bytes) }
    val info = Mp4Info.read(path.toString())
    platformFileSystem.delete(path)
    val audio = info?.audio ?: return "no sound track in ${info?.tracks?.map { it.format }}"
    return "a ${audio.format} track of ${audio.sampleCount} samples, ${audio.duration} of ${audio.timescale} a second"
}

/**
 * Makes each audio graph the page starts from now on stay suspended, as a loaded machine's audio
 * is before it starts, so no sound comes; what [restoreSound] puts back.
 */
private fun stallSound(): JsAny = js("""
    (function () {
        var Real = globalThis.AudioContext;
        globalThis.AudioContext = function (options) {
            var context = new Real(options);
            context.suspend();
            context.resume = function () { return Promise.resolve(); };
            return context;
        };
        return Real;
    })()
""")

/** Puts back the audio graphs [stallSound] stalled. */
private fun restoreSound(real: JsAny): Unit = js("globalThis.AudioContext = real")

/** The browser, and which sound in MP4 its recorder says it writes, for a failure to say. */
private fun browserSound(): String = js("""
    (function () {
        var types = ['audio/mp4;codecs=mp4a.40.2', 'audio/mp4;codecs=opus'];
        var recorder = typeof MediaRecorder === 'undefined' ? 'no MediaRecorder'
            : types.map(function (type) { return type + ' ' + MediaRecorder.isTypeSupported(type); }).join(', ');
        return navigator.userAgent + '; ' + recorder;
    })()
""")

/**
 * How many seconds of sound the browser decodes from [bytes], a recording, or the decoder's
 * failure where it can't.
 */
private fun heardSeconds(bytes: BytesJs): Promise<JsAny> = js("""
    (async function () {
        try {
            var context = new OfflineAudioContext(1, 1, 48000);
            var copy = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
            return (await context.decodeAudioData(copy)).duration;
        } catch (e) {
            return String(e);
        }
    })()
""")
