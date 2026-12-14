package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IosMovieRecorderTest {
    /** A directory of this test's own, deleted after it. */
    private val directory: Path =
        (NSTemporaryDirectory() + "movie-${Random.nextLong().toULong()}").toPath().also {
            FileSystem.SYSTEM.createDirectories(it)
        }

    /** Where the recording's file goes. */
    private val target = directory / "movie.mov"

    /** The capture clock. */
    private val clock = FakeClock(T0)

    /** The writers the recorder makes. */
    private val writers = FakeMovieWriters(setOf(VideoCodec.H264))

    /** Counts the buffers the recorder still holds. */
    private val ledger = BufferLedger()

    /** The recorder. */
    private val recorder = IosMovieRecorder(clock, writers, MediaIo(temporaryDirectory = directory))

    @AfterTest
    fun deleteDirectory() {
        FileSystem.SYSTEM.deleteRecursively(directory)
    }

    /** The one writer made. */
    private val writer: FakeMovieWriter
        get() = writers.created.single()

    /** Hands over a frame captured [at] nanoseconds after [T0], as it arrives just after. */
    private fun IosRecording.frame(at: Long) {
        clock.now = maxOf(clock.now, T0 + at + 1_000_000)
        FakeBuffer(T0 + at, FRAME, 1, 0, 640, 480, ledger).use { video(it) }
    }

    /** Hands over 10 ms of sound captured from [at] nanoseconds after [T0], as it arrives. */
    private fun IosRecording.sound(at: Long) {
        clock.now = maxOf(clock.now, T0 + at + BUFFER)
        FakeBuffer(T0 + at, BUFFER, 480, RATE, 0, 0, ledger).use { audio(it) }
    }

    /**
     * Hands over the frames and sound captured from [from] until [until] after [T0], in the
     * order they arrive: frames 30 a second, at whole frames from [T0], and 10 ms of sound at a
     * time.
     */
    private fun IosRecording.feed(from: Long, until: Long, frames: Boolean = true, sound: Boolean = true) {
        val events = mutableListOf<Pair<Long, () -> Unit>>()
        if (frames) {
            var index = 0L
            while (frameAt(index) < until) {
                val at = frameAt(index++)
                if (at >= from) events += at + MS to { frame(at) }
            }
        }
        if (sound) {
            var at = from
            while (at < until) {
                val start = at
                events += start + BUFFER to { sound(start) }
                at += BUFFER
            }
        }
        events.sortedBy { it.first }.forEach { it.second() }
    }

    /** When frame [index] is captured, at exactly 30 frames a second, after [T0]. */
    private fun frameAt(index: Long): Long = index * 1_000_000_000L / 30

    /** Starts recording [request] to [target] in this test. */
    private fun TestScope.start(request: MovieRequest = MovieRequest(audio = MONO)): IosRecording =
        recorder.start(MediaDestination.File(target.toString()), request, this)

    @Test
    fun framesAndSoundShareOneTimelineFromTheFirstFrame() = runTest {
        val recording = start()
        assertEquals(MovieState.STARTING, recording.state.value)
        // Sound from before the first frame waits, then keeps only what came after it.
        recording.sound(0)
        recording.frame(5 * MS)
        assertEquals(MovieState.RECORDING, recording.state.value)
        recording.awaitStarted()
        recording.sound(10 * MS)
        recording.frame(5 * MS + FRAME)
        recording.sound(20 * MS)
        recording.sound(30 * MS)
        clock.now = T0 + 50 * MS
        recording.stop()
        assertEquals(MovieState.STOPPING, recording.state.value)
        recording.sound(40 * MS)
        recording.frame(5 * MS + 2 * FRAME)

        val media = recording.finished()

        assertEquals(listOf(0L, FRAME), writer.video)
        assertEquals(
            listOf(
                WrittenSound(240, 240, 0),
                WrittenSound(0, 480, 240),
                WrittenSound(0, 480, 720),
                WrittenSound(0, 480, 1200),
                WrittenSound(0, 480, 1680),
            ),
            writer.audio,
        )
        assertTrue(writer.finished)
        assertEquals(MimeType.QUICKTIME, media.mimeType)
        assertEquals(MediaOrientation.NORMAL, media.orientation, "frames come upright")
        assertEquals(target.toString(), assertIs<MediaSource.File>(media.source).path)
        assertEquals(listOf(target), FileSystem.SYSTEM.list(directory), "no part file is left")
        assertEquals(MovieState.ENDED, recording.state.value)
        assertEquals(640 to 480, writer.format.width to writer.format.height)
        assertEquals(MONO, writer.format.audio)
        assertEquals(0, ledger.open, "every buffer kept was let go")
    }

    @Test
    fun aPauseCutsTheSameTimeOutOfBothStreamsAndTimestampsOnlyGoUp() = runTest {
        val recording = start()
        recording.feed(0, 500 * MS)
        clock.now = T0 + 500 * MS
        assertTrue(recording.pause())
        assertFalse(recording.pause(), "already paused")
        assertEquals(MovieState.PAUSED, recording.state.value)
        // The camera and microphone go on while paused; the recording skips it all.
        recording.feed(500 * MS, 1_500 * MS)
        clock.now = T0 + 1_500 * MS
        assertTrue(recording.resume())
        assertFalse(recording.resume(), "not paused")
        assertEquals(MovieState.RECORDING, recording.state.value)
        recording.feed(1_500 * MS, 2_000 * MS)
        clock.now = T0 + 2_000 * MS
        recording.stop()
        recording.feed(2_000 * MS, 2_100 * MS)
        recording.finished()

        val frames = writer.video
        assertEquals(30, frames.size)
        frames.zipWithNext().forEach { (a, b) ->
            assertTrue(b > a, "timestamps go up")
            assertTrue(b - a in FRAME - 1_000..FRAME + 1_000, "no gap where the pause was: ${b - a}")
        }
        var end = 0L
        writer.audio.forEach {
            assertEquals(end, it.fileFrame, "the sound follows on without a gap or an overlap")
            end += it.count
        }
        // A second of sound, as a second was recorded, to the sample.
        assertEquals(RATE.toLong(), end)
        assertNear(1_000 * MS, recording.progress.value.recordedNanos, MS, "recorded")
        assertEquals(30, recording.progress.value.frames)
    }

    @Test
    fun whatWasCapturedBeforeTheStopIsKeptThoughItArrivesAfter() = runTest {
        val recording = start(MovieRequest())
        recording.frame(0)
        recording.frame(FRAME)
        clock.now = T0 + 3 * FRAME
        recording.stop()
        // The camera's queue still held this frame.
        recording.frame(2 * FRAME)
        assertEquals(MovieState.STOPPING, recording.state.value)
        recording.frame(3 * FRAME)
        recording.frame(4 * FRAME)
        recording.finished()

        assertEquals(listOf(0L, FRAME, 2 * FRAME), writer.video)
        assertEquals(null, writer.format.audio)
    }

    @Test
    fun aStopWhoseLateBuffersNeverComeStillFinishesTheFile() = runTest {
        val recording = start(MovieRequest(audio = MONO, drainTimeoutMillis = 200))
        recording.feed(0, 100 * MS)
        clock.now = T0 + 100 * MS
        recording.stop()

        recording.finished()

        assertTrue(writer.finished)
        assertTrue(FileSystem.SYSTEM.exists(target))
    }

    @Test
    fun cancellingDeletesTheFile() = runTest {
        val recording = start()
        recording.feed(0, 300 * MS)
        assertTrue(FileSystem.SYSTEM.list(directory).single().name.endsWith(".part"))

        recording.cancel()

        assertFailsWith<CancellationException> { recording.finished() }
        assertTrue(writer.cancelled)
        assertFalse(writer.finished)
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
        assertEquals(MovieState.ENDED, recording.state.value)
        recording.feed(300 * MS, 400 * MS)
        assertEquals(0, ledger.open, "nothing's kept once it's over")
    }

    @Test
    fun noFrameMeansNothingWasRecordedAndThereIsNoFile() = runTest {
        val recording = start(MovieRequest(audio = MONO, firstFrameTimeoutMillis = 100))
        recording.sound(0)

        val failure = assertFailsWith<IosCaptureException> { recording.finished() }

        assertEquals(IosCaptureFailure.NothingRecorded, failure.failure)
        assertFailsWith<IosCaptureException> { recording.awaitStarted() }
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
        assertEquals(0, ledger.open)
    }

    @Test
    fun stoppingBeforeTheFirstFrameRecordsNothing() = runTest {
        val recording = start()
        recording.stop()

        assertEquals(
            IosCaptureFailure.NothingRecorded,
            assertFailsWith<IosCaptureException> { recording.finished() }.failure,
        )
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun startRecordingConnectsTheRecordingAndReturnsOnceTheFirstFrameIsIn() = runTest {
        var connected: IosRecording? = null
        val starting = async(start = CoroutineStart.UNDISPATCHED) {
            recorder.startRecording(target.toString(), MovieRequest(), this@runTest) { connected = it }
        }
        testScheduler.runCurrent()
        assertFalse(starting.isCompleted, "no frame yet")
        val recording = connected!!

        recording.frame(0)

        assertEquals(recording, starting.await())
        recording.stop()
        recording.frame(FRAME)
        recording.finished()
        assertTrue(FileSystem.SYSTEM.exists(target))
    }

    @Test
    fun aFailingEncoderEndsTheRecordingAndLeavesNoFile() = runTest {
        val recording = start()
        recording.feed(0, 200 * MS)
        writer.failWith = -11800
        recording.frame(200 * MS + FRAME)

        val failure = assertFailsWith<IosCaptureException> { recording.finished() }

        assertEquals(IosCaptureFailure.CameraFailed(-11800), failure.failure)
        assertTrue(writer.cancelled)
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun aFileThatFailsToFinishIsDeleted() = runTest {
        val recording = start(MovieRequest())
        recording.frame(0)
        writer.finishFailure = -11847
        recording.stop()
        recording.frame(FRAME)

        assertEquals(
            IosCaptureFailure.CameraFailed(-11847),
            assertFailsWith<IosCaptureException> { recording.finished() }.failure,
        )
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun aCodecTheDeviceLacksIsUnsupportedBeforeAnythingStarts() = runTest {
        val failure = assertFailsWith<IosCaptureException> { start(MovieRequest(VideoCodec.HEVC)) }

        assertEquals(IosCaptureFailure.Unsupported("HEVC video"), failure.failure)
        assertEquals(
            IosCaptureFailure.Unsupported("HEVC video"), recorder.unsupported(MovieRequest(VideoCodec.HEVC)))
        assertEquals(null, recorder.unsupported(MovieRequest(VideoCodec.H264)))
        assertTrue(writers.created.isEmpty())
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun settingsTheEncoderRefusesAreUnsupported() = runTest {
        writers.refuse = true
        val recording = start(MovieRequest())
        recording.frame(0)

        val failure = assertFailsWith<IosCaptureException> { recording.finished() }

        assertEquals(IosCaptureFailure.Unsupported("H.264 video at 640x480"), failure.failure)
        assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
    }

    @Test
    fun aDurationLimitEndsTheRecordingAtTheFrameThatWouldPassIt() = runTest {
        val recording = start(MovieRequest(audio = MONO, maxDurationNanos = 1_000 * MS))
        recording.feed(0, 1_200 * MS)

        recording.finished()

        assertEquals(30, writer.video.size, "a second at 30 frames a second")
        assertTrue(recording.progress.value.reachedLimit)
        val sound = writer.audio.sumOf { it.count }
        assertEquals(RATE.toLong(), sound.toLong(), "the sound ends where the last frame does")
    }

    @Test
    fun aSizeLimitEndsTheRecordingBeforeTheFilePassesIt() = runTest {
        val limit = 400_000L
        val recording = start(MovieRequest(bitRate = 1_000_000, maxBytes = limit))
        recording.feed(0, 3_000 * MS, sound = false)

        recording.finished()

        assertTrue(recording.progress.value.reachedLimit)
        val size = FileSystem.SYSTEM.metadata(target).size!!
        assertTrue(size < limit, "$size bytes")
        assertTrue(writer.video.size in 10..30, "${writer.video.size} frames")
    }

    @Test
    fun anInterruptionEndsTheRecordingWithWhatItHas() = runTest {
        val recording = start()
        recording.feed(0, 500 * MS)
        clock.now = T0 + 600 * MS

        recording.interrupted()
        recording.feed(600 * MS, 700 * MS)
        val media = recording.finished()

        assertTrue(recording.progress.value.interrupted)
        assertTrue(writer.finished)
        assertEquals(15, writer.video.size)
        assertEquals(target.toString(), assertIs<MediaSource.File>(media.source).path)
        assertEquals(0, ledger.open)
    }

    @Test
    fun framesTheEncoderIsntReadyForAreDroppedAndCounted() = runTest {
        val recording = start(MovieRequest())
        recording.frame(0)
        writer.ready = false
        recording.frame(FRAME)
        recording.frame(2 * FRAME)
        writer.ready = true
        recording.frame(3 * FRAME)
        clock.now = T0 + 4 * FRAME
        recording.stop()
        recording.frame(4 * FRAME)
        recording.finished()

        assertEquals(listOf(0L, 3 * FRAME), writer.video)
        assertEquals(2, recording.progress.value.droppedFrames)
        assertEquals(2, recording.progress.value.frames)
    }

    @Test
    fun aRecordingGoesToMemoryOrPhotosThroughATemporaryFile() = runTest {
        val photos = FakePhotoLibrary(LibraryAccess.AUTHORIZED)
        val recorder = IosMovieRecorder(
            clock, writers, MediaIo(temporaryDirectory = directory, library = PhotosLibrary(photos)))
        for (destination in listOf(MediaDestination.Memory, MediaDestination.Library)) {
            val recording = recorder.start(destination, MovieRequest(), this)
            recording.frame(0)
            clock.now = T0 + FRAME
            recording.stop()
            recording.frame(FRAME)
            val media = recording.finished()
            when (destination) {
                MediaDestination.Memory -> assertEquals(
                    FakeMovieWriter.HEADER_BYTES + 10_000, assertIs<MediaSource.Memory>(media.source).bytes.size)
                else -> {
                    val reference = assertIs<MediaSource.Library>(media.source).reference
                    assertTrue(photos.items.getValue(reference.value).video)
                }
            }
            assertEquals(emptyList(), FileSystem.SYSTEM.list(directory))
            clock.now = T0
        }
    }

    @Test
    fun framesAreCutToTheCropInEvenPixels() = runTest {
        val recording = start(MovieRequest(crop = Rect(0.1f, 0.1f, 0.55f, 0.9f)))
        recording.frame(0)
        clock.now = T0 + FRAME
        recording.stop()
        recording.frame(FRAME)
        recording.finished()

        assertEquals(288 to 384, writer.format.width to writer.format.height)
        assertEquals(IosRecording.defaultBitRate(288, 384, 30.0, VideoCodec.H264), writer.format.bitRate)
    }

    @Test
    fun theDefaultBitRateSuitsTheFrameSizeAndCodec() {
        assertEquals(6_220_800, IosRecording.defaultBitRate(1920, 1080, 30.0, VideoCodec.H264))
        assertEquals(4_043_520, IosRecording.defaultBitRate(1920, 1080, 30.0, VideoCodec.HEVC))
        assertEquals(500_000, IosRecording.defaultBitRate(160, 120, 15.0, VideoCodec.H264))
    }

    private companion object {
        /** When the tests' captures start, on the capture clock. */
        const val T0 = 5_000_000_000_000L

        /** A millisecond, in nanoseconds. */
        const val MS = 1_000_000L

        /** A frame at 30 frames a second. */
        const val FRAME = 33_333_333L

        /** 10 ms, a sound buffer's length. */
        const val BUFFER = 10_000_000L

        /** The sound's sample rate. */
        const val RATE = 48_000

        /** Mono sound at [RATE]. */
        val MONO = AudioTrackFormat(RATE, 1)
    }
}
