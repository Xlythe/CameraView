@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVLinearPCMBitDepthKey
import platform.AVFAudio.AVLinearPCMIsBigEndianKey
import platform.AVFAudio.AVLinearPCMIsFloatKey
import platform.AVFAudio.AVLinearPCMIsNonInterleaved
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.loadTracksWithMediaType
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreMedia.CMBlockBufferCopyDataBytes
import platform.CoreMedia.CMBlockBufferGetDataLength
import platform.CoreMedia.CMSampleBufferGetDataBuffer
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSNumber
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * AVAssetWriter itself, fed synthetic frames and sound on a capture clock the test runs, as a
 * camera's and a microphone's data outputs hand them over; then the file read back with
 * AVAssetReader.
 */
class AvfMovieWriterTest {
    /** A directory of this test's own, deleted after it. */
    private val directory: Path =
        (NSTemporaryDirectory() + "avf-${Random.nextLong().toULong()}").toPath().also {
            FileSystem.SYSTEM.createDirectories(it)
        }

    @AfterTest
    fun deleteDirectory() {
        FileSystem.SYSTEM.deleteRecursively(directory)
    }

    /** Where the app says the recording was made. */
    private val location = CaptureLocation(-33.856785, 151.215302, altitudeMeters = 12.5, timestampMillis = 0)

    @Test
    fun tenSecondsWithAPauseKeepPictureAndSoundTogether() = runBlocking {
        val target = directory / "ten.mov"
        val clock = FakeClock(T0)
        val recorder = IosMovieRecorder(clock, AvfMovieWriters, MediaIo(temporaryDirectory = directory))
        val request = MovieRequest(
            audio = AudioTrackFormat(RATE, 1),
            metadata = CaptureMetadata(location),
            realTime = false,
        )
        val recording = recorder.start(MediaDestination.File(target.toString()), request, this)
        val cost = Feeder(clock, recording, WIDTH, HEIGHT).run(
            until = 11_100 * MS,
            pauseAt = 4_500 * MS,
            resumeAt = 5_500 * MS,
            stopAt = 11_000 * MS,
        )
        val media = recording.finished()
        assertEquals(target.toString(), (media.source as MediaSource.File).path)
        assertEquals(listOf(target), FileSystem.SYSTEM.list(directory))

        val movie = readMovie(target)
        // 4.5 s before the pause and 5.5 s after it.
        assertEquals(300, movie.frames.size, "frames")
        assertEquals(0L, movie.frames.first().first, "the first frame is the file's zero")
        movie.frames.zipWithNext().forEach { (a, b) ->
            assertTrue(b.first > a.first, "timestamps go up: ${a.first} then ${b.first}")
            val step = b.first - a.first
            assertTrue(abs(step - FRAME) < MS, "no gap, where the pause was too: $step")
        }
        val duration = movie.frames.last().first + FRAME
        assertNear(10_000 * MS, duration, MS, "ten seconds")
        val fps = movie.frames.size * 1e9 / duration
        assertEquals(30.0, fps, 0.01)

        // The flashes and beeps at 1, 3, 7 and 9 s of capture land 1 s earlier after the pause.
        val expected = listOf(1_000 * MS, 3_000 * MS, 6_000 * MS, 8_000 * MS)
        val flashes = movie.flashes()
        val beeps = movie.beeps()
        assertEquals(expected.size, flashes.size, "flashes at $flashes")
        assertEquals(expected.size, beeps.size, "beeps at $beeps")
        flashes.zip(expected).forEach { (flash, at) -> assertNear(at, flash, MS, "a flash") }
        val offsets = beeps.zip(flashes).map { (beep, flash) -> beep - flash }
        println("IOS-SIM A/V offsets (beep - flash), µs: ${offsets.map { it / 1_000 }}")
        offsets.forEach { assertTrue(abs(it) < FRAME, "sound within a frame of the picture: $it ns") }
        assertEquals(10.0, movie.soundSeconds, 0.03, "ten seconds of sound")

        val bytes = FileSystem.SYSTEM.read(target) { readByteArray() }
        assertTrue(bytes.contains("avc1"), "H.264")
        // Where Apple's camera writes it, and as user data, ©xyz, which ffprobe reads.
        assertTrue(bytes.contains("com.apple.quicktime.location.ISO6709"), "Apple's location key")
        assertTrue(bytes.contains(byteArrayOf(0xA9.toByte()) + "xyz".encodeToByteArray()), "©xyz")
        assertEquals(2, bytes.count(iso6709(location)), "the location, as ${iso6709(location)}")
        println("IOS-SIM H.264 ${WIDTH}x$HEIGHT: ${cost.formatPerFrame()} a frame, ${bytes.size} bytes")
    }

    @Test
    fun aLiveRecordingAtTheCamerasPaceKeepsEveryFrame() = runBlocking {
        val target = directory / "live.mov"
        val clock = FakeClock(T0)
        val recorder = IosMovieRecorder(clock, AvfMovieWriters, MediaIo(temporaryDirectory = directory))
        // As an app records: buffers come live, and the encoder drops what it isn't ready for.
        val recording = recorder.start(
            MediaDestination.File(target.toString()), MovieRequest(audio = AudioTrackFormat(RATE, 1)), this)
        Feeder(clock, recording, WIDTH, HEIGHT).run(until = 3_100 * MS, stopAt = 3_000 * MS, paced = true)
        recording.finished()

        assertEquals(0, recording.progress.value.droppedFrames, "dropped")
        val movie = readMovie(target)
        assertEquals(90, movie.frames.size)
        val beeps = movie.beeps()
        val flashes = movie.flashes()
        assertEquals(listOf(1_000 * MS), flashes.map { (it + MS / 2) / MS * MS })
        val offset = beeps.single() - flashes.single()
        assertTrue(abs(offset) < FRAME, "in sync: $offset ns")
        println("IOS-SIM live A/V offset: ${offset / 1_000} µs")
    }

    @Test
    fun cancellingLeavesNoFile() = runBlocking {
        val clock = FakeClock(T0)
        val recorder = IosMovieRecorder(clock, AvfMovieWriters, MediaIo(temporaryDirectory = directory))
        val recording = recorder.start(
            MediaDestination.File((directory / "cancelled.mov").toString()),
            MovieRequest(audio = AudioTrackFormat(RATE, 1), realTime = false),
            this,
        )
        Feeder(clock, recording, WIDTH, HEIGHT).run(until = 1_000 * MS)
        assertTrue(FileSystem.SYSTEM.list(directory).single().name.endsWith(".part"))

        recording.cancel()

        assertFailsWith<CancellationException> { recording.finished() }
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun hevcIsRecordedWhereTheDeviceEncodesItAndUnsupportedWhereNot() = runBlocking {
        val clock = FakeClock(T0)
        val recorder = IosMovieRecorder(clock, AvfMovieWriters, MediaIo(temporaryDirectory = directory))
        val target = directory / "hevc.mov"
        val request = MovieRequest(VideoCodec.HEVC, realTime = false)
        val supported = AvfMovieWriters.supports(VideoCodec.HEVC)
        println("IOS-SIM HEVC encoder: $supported")
        if (!supported) {
            assertEquals(
                IosCaptureFailure.Unsupported("HEVC video"),
                assertFailsWith<IosCaptureException> {
                    recorder.start(MediaDestination.File(target.toString()), request, this)
                }.failure,
            )
            return@runBlocking
        }
        val recording = recorder.start(MediaDestination.File(target.toString()), request, this)
        Feeder(clock, recording, WIDTH, HEIGHT).run(until = 1_100 * MS, stopAt = 1_000 * MS)
        recording.finished()

        assertEquals(30, readMovie(target, sound = false).frames.size)
        assertTrue(FileSystem.SYSTEM.read(target) { readByteArray() }.contains("hvc1"), "HEVC")
    }

    @Test
    fun encodeCostPerFrame() = runBlocking {
        for ((width, height) in listOf(1280 to 720, 1920 to 1080)) {
            val clock = FakeClock(T0)
            val recorder = IosMovieRecorder(clock, AvfMovieWriters, MediaIo(temporaryDirectory = directory))
            val target = directory / "cost-$height.mov"
            val recording = recorder.start(
                MediaDestination.File(target.toString()), MovieRequest(realTime = false), this)
            val cost = Feeder(clock, recording, width, height)
                .run(until = 3_100 * MS, stopAt = 3_000 * MS, sound = false)
            recording.finished()
            assertEquals(90, readMovie(target, sound = false).frames.size)
            println("IOS-SIM H.264 ${width}x$height: ${cost.formatPerFrame()} a frame")
            FileSystem.SYSTEM.delete(target)
        }
    }

    @Test
    fun framesAreCutToTheViewfindersPartInEitherPixelFormat() = runBlocking {
        for (yuv in listOf(false, true)) {
            val clock = FakeClock(T0)
            val recorder = IosMovieRecorder(clock, AvfMovieWriters, MediaIo(temporaryDirectory = directory))
            val target = directory / "crop-$yuv.mov"
            // The top right quarter: green in the BGRA frames, red in the 4:2:0 ones.
            val request = MovieRequest(crop = Rect(0.5f, 0f, 1f, 0.5f), realTime = false)
            val recording = recorder.start(MediaDestination.File(target.toString()), request, this)
            val frame = SampleBuffer.adopt(
                if (yuv) {
                    synthetic420Buffer(640, 480, 0, FRAME) { x, y ->
                        if (x >= 320 && y < 240) Triple(150, 90, 240) else Triple(50, 128, 128)
                    }
                } else {
                    syntheticVideoBuffer(640, 480, 0, FRAME) { x, y -> quadrantColour(x, y, 640, 480) }
                })
            for (index in 0..10) {
                if (index == 10) recording.stop()
                clock.now = T0 + frameAt(index) + MS
                frame.copy(0, 1, T0 + frameAt(index), SampleBuffer.NANOS)!!.use { recording.video(it) }
            }
            recording.finished()
            frame.close()

            val movie = readMovie(target, sound = false)
            assertEquals(10, movie.frames.size)
            assertEquals(240, movie.firstFrame.size)
            assertEquals(320, movie.firstFrame[0].size)
            val colour = if (yuv) "red" else "green"
            assertEquals(listOf(colour, colour, colour, colour), corners(movie.firstFrame), "4:2:0 $yuv")
        }
    }

    @Test
    fun locationsAreWrittenAsIso6709() {
        assertEquals("-33.8568+151.2153+012.500/", iso6709(location))
        assertEquals("+00.0000-000.1200/", iso6709(CaptureLocation(0.0, -0.12, timestampMillis = 0)))
        assertEquals(
            "+51.5000+000.0000-001.000/",
            iso6709(CaptureLocation(51.5, 0.0, altitudeMeters = -1.0, timestampMillis = 0)),
        )
    }

    /** What the camera and microphone would hand over, on the test's clock. */
    private class Feeder(
        /** The capture clock. */
        private val clock: FakeClock,
        /** Where it goes. */
        private val recording: IosRecording,
        /** The frames' width. */
        width: Int,
        /** The frames' height. */
        height: Int,
    ) {
        /** A grey frame, restamped for each. */
        private val grey = SampleBuffer.adopt(syntheticVideoBuffer(width, height, 0x404040, 0, FRAME))

        /** A white frame, a flash. */
        private val white = SampleBuffer.adopt(syntheticVideoBuffer(width, height, 0xFFFFFF, 0, FRAME))

        /** Time spent handing frames to the recording, to the writer's encoder, in total. */
        private var spent = 0L

        /** Frames handed over. */
        private var count = 0

        /**
         * Hands over frames and sound captured until [until], each as it would arrive, and
         * pauses, resumes and stops the recording at the times given. Flashes and beeps mark 1,
         * 3, 7 and 9 s.
         */
        fun run(
            until: Long,
            pauseAt: Long? = null,
            resumeAt: Long? = null,
            stopAt: Long? = null,
            sound: Boolean = true,
            paced: Boolean = false,
        ): Feeder {
            // Controls first, so one comes before a buffer arriving at the same moment.
            val events = mutableListOf<Pair<Long, () -> Unit>>()
            pauseAt?.let { events += it to { check(recording.pause()) } }
            resumeAt?.let { events += it to { check(recording.resume()) } }
            stopAt?.let { events += it to { recording.stop() } }
            var frame = 0
            while (frameAt(frame) < until) {
                val index = frame++
                events += frameAt(index) + MS to { video(index) }
            }
            if (sound) {
                var first = 0L
                while (sampleAt(first) < until) {
                    val start = first
                    events += sampleAt(start + SOUND_BUFFER) to { audio(start) }
                    first += SOUND_BUFFER
                }
            }
            // In the order things arrive, and where [paced] says, when: as fast as a camera.
            val began = TimeSource.Monotonic.markNow()
            events.sortedBy { it.first }.forEach { (at, event) ->
                if (paced) {
                    val ahead = at - began.elapsedNow().inWholeNanoseconds
                    if (ahead > 0) NSThread.sleepForTimeInterval(ahead / 1e9)
                }
                clock.now = T0 + at
                event()
            }
            return this
        }

        /** Hands over frame [index]. */
        private fun video(index: Int) {
            val marker = MARKERS.any { it == frameAt(index) }
            val copy = (if (marker) white else grey).copy(0, 1, T0 + frameAt(index), SampleBuffer.NANOS)!!
            val started = TimeSource.Monotonic.markNow()
            recording.video(copy)
            spent += started.elapsedNow().inWholeNanoseconds
            count++
            copy.close()
        }

        /** Hands over the sound buffer starting at sample [first]. */
        private fun audio(first: Long) {
            val samples = ShortArray(SOUND_BUFFER.toInt()) { i ->
                val sample = first + i
                val beep = MARKERS.firstOrNull {
                    val onset = it * RATE / 1_000_000_000
                    sample >= onset && sample < onset + RATE / 10
                }
                if (beep == null) 0 else (20_000 * sin(2 * PI * 1_000 * sample / RATE)).roundToInt().toShort()
            }
            SampleBuffer.adopt(syntheticAudioBuffer(samples, RATE, 1, T0 + sampleAt(first)))
                .use { recording.audio(it) }
        }

        /** The average time a frame took, as text. */
        fun formatPerFrame(): String {
            val micros = spent / count.coerceAtLeast(1) / 1_000
            return "${micros / 1_000}.${(micros % 1_000).toString().padStart(3, '0')} ms"
        }
    }

    /** A recording as AVAssetReader decodes it. */
    private class Movie(
        /** Each frame's time and its centre's brightness, 0 to 255. */
        val frames: List<Pair<Long, Int>>,
        /** The first frame's pixels, row by row, as 0xRRGGBB. */
        val firstFrame: Array<IntArray>,
        /** The sound, as it plays. */
        val sound: ShortArray,
        /** The time of the sound's first sample. */
        val soundStart: Long,
    ) {
        /** How long the sound plays. */
        val soundSeconds: Double
            get() = sound.size.toDouble() / RATE

        /** When each flash begins: a bright frame after a dark one. */
        fun flashes(): List<Long> = frames.zipWithNext()
            .filter { (a, b) -> a.second < 128 && b.second >= 128 }
            .map { it.second.first }

        /** When each beep begins: the first loud sample after 50 ms of quiet. */
        fun beeps(): List<Long> {
            val onsets = mutableListOf<Long>()
            var quiet = 0
            for ((index, sample) in sound.withIndex()) {
                if (abs(sample.toInt()) < LOUD) {
                    quiet++
                    continue
                }
                if (quiet >= RATE / 20) onsets += soundStart + index * 1_000_000_000L / RATE
                quiet = 0
            }
            return onsets
        }
    }

    /** Reads [path]'s frames and, where [sound] says, its sound, decoded. */
    private fun readMovie(path: Path, sound: Boolean = true): Movie {
        val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path.toString()), null)
        val video = tracksOf(asset, AVMediaTypeVideo).single()
        val frames = mutableListOf<Pair<Long, Int>>()
        var first = emptyArray<IntArray>()
        val bgra = mapOf<Any?, Any?>(
            key(kCVPixelBufferPixelFormatTypeKey) to NSNumber(unsignedInt = kCVPixelFormatType_32BGRA))
        read(asset, video, bgra) {
            val pixels = CMSampleBufferGetImageBuffer(it)!!
            CVPixelBufferLockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
            val base = CVPixelBufferGetBaseAddress(pixels)!!.reinterpret<UByteVar>()
            val stride = CVPixelBufferGetBytesPerRow(pixels).toInt()
            val width = CVPixelBufferGetWidth(pixels).toInt()
            val height = CVPixelBufferGetHeight(pixels).toInt()
            val at = stride * (height / 2) + width / 2 * 4
            frames += nanosOf(it) to base[at + 1].toInt()
            if (first.isEmpty()) {
                first = Array(height) { y ->
                    IntArray(width) { x ->
                        val pixel = y * stride + x * 4
                        (base[pixel + 2].toInt() shl 16) or (base[pixel + 1].toInt() shl 8) or base[pixel].toInt()
                    }
                }
            }
            CVPixelBufferUnlockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
        }
        if (!sound) return Movie(frames, first, ShortArray(0), 0)
        val audio = tracksOf(asset, AVMediaTypeAudio).single()
        val samples = mutableListOf<Short>()
        var start = -1L
        read(
            asset, audio,
            mapOf<Any?, Any?>(
                AVFormatIDKey to NSNumber(unsignedInt = kAudioFormatLinearPCM),
                AVLinearPCMBitDepthKey to NSNumber(int = 16),
                AVLinearPCMIsFloatKey to NSNumber(bool = false),
                AVLinearPCMIsBigEndianKey to NSNumber(bool = false),
                AVLinearPCMIsNonInterleaved to NSNumber(bool = false),
                AVSampleRateKey to NSNumber(double = RATE.toDouble()),
                AVNumberOfChannelsKey to NSNumber(int = 1),
            ),
        ) {
            if (start < 0) start = nanosOf(it)
            val block = CMSampleBufferGetDataBuffer(it)!!
            val length = CMBlockBufferGetDataLength(block).toInt()
            val shorts = ShortArray(length / 2)
            shorts.usePinned { pinned ->
                CMBlockBufferCopyDataBytes(block, 0u, length.toULong(), pinned.addressOf(0))
            }
            samples += shorts.toList()
        }
        println("IOS-SIM sound starts at ${start / 1_000} µs, ${samples.size} samples")
        return Movie(frames, first, samples.toShortArray(), start)
    }

    /** [asset]'s tracks of [type], loaded as AVFoundation asks from iOS 15. */
    private fun tracksOf(asset: AVURLAsset, type: String?): List<AVAssetTrack> {
        var tracks: List<AVAssetTrack> = emptyList()
        val done = dispatch_semaphore_create(0)
        asset.loadTracksWithMediaType(type!!) { loaded, _ ->
            tracks = loaded.orEmpty().filterIsInstance<AVAssetTrack>()
            dispatch_semaphore_signal(done)
        }
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        return tracks
    }

    /** Decodes [track] of [asset] as [settings] say, handing each buffer to [each]. */
    private fun read(
        asset: AVURLAsset,
        track: AVAssetTrack,
        settings: Map<Any?, Any?>,
        each: (CMSampleBufferRef) -> Unit,
    ) {
        val reader = AVAssetReader.assetReaderWithAsset(asset, null)!!
        val output = AVAssetReaderTrackOutput.assetReaderTrackOutputWithTrack(track, settings)
        reader.addOutput(output)
        check(reader.startReading()) { "AVAssetReader can't read it: ${reader.error?.localizedDescription}" }
        while (true) {
            val buffer = output.copyNextSampleBuffer() ?: break
            each(buffer)
            CFRelease(buffer)
        }
    }

    /** [buffer]'s presentation time, in nanoseconds. */
    private fun nanosOf(buffer: CMSampleBufferRef): Long =
        CMSampleBufferGetPresentationTimeStamp(buffer).useContents { value * 1_000_000_000L / timescale }

    /** Whether these bytes hold [text], as ASCII. */
    private fun ByteArray.contains(text: String): Boolean = contains(text.encodeToByteArray())

    /** Whether these bytes hold [needle]. */
    private fun ByteArray.contains(needle: ByteArray): Boolean = count(needle) > 0

    /** How many times these bytes hold [text], as ASCII. */
    private fun ByteArray.count(text: String): Int = count(text.encodeToByteArray())

    /** How many times these bytes hold [needle]. */
    private fun ByteArray.count(needle: ByteArray): Int =
        (0..size - needle.size).count { start -> needle.indices.all { this[start + it] == needle[it] } }

    private companion object {
        /** When the tests' captures start, on the capture clock. */
        const val T0 = 7_000_000_000_000L

        /** A millisecond, in nanoseconds. */
        const val MS = 1_000_000L

        /** A frame at 30 frames a second, rounded down to the nanosecond. */
        const val FRAME = 33_333_333L

        /** The frames' size. */
        const val WIDTH = 640

        /** The frames' height. */
        const val HEIGHT = 360

        /** The sound's sample rate. */
        const val RATE = 48_000

        /** Sample frames in each sound buffer, as a microphone's data output hands over. */
        const val SOUND_BUFFER = 1_024L

        /** A sample this loud or louder is a beep's: a fifth of its peak. */
        const val LOUD = 4_000

        /** When the flashes and beeps are captured, in nanoseconds after [T0]. */
        val MARKERS = listOf(1_000 * MS, 3_000 * MS, 7_000 * MS, 9_000 * MS)

        /** When frame [index] is captured, exactly, after [T0]. */
        fun frameAt(index: Int): Long = index * 1_000_000_000L / 30

        /** When sample [index] is captured after [T0]. */
        fun sampleAt(index: Long): Long = index * 1_000_000_000L / RATE

        /** [ref], a Core Foundation string constant, as the string it is. */
        fun key(ref: platform.CoreFoundation.CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String
    }
}
