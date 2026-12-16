package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaSource
import com.xlythe.camera.compose.Mp4Info
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Recordings from `videotestsrc` and `audiotestsrc`, both live on the system clock as a camera
 * and a microphone are, through the machine's own encoders. Each file is read back twice: its
 * boxes by [Mp4Reader], which shares nothing with the muxer, and its pictures and sound decoded by
 * GStreamer, to find markers. No camera or microphone is opened.
 */
class VideoRecorderTest {
    /** Folders the test made, deleted after it. */
    private val made = mutableListOf<File>()

    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @AfterTest
    fun deleteWhatWasMade() {
        made.forEach { it.deleteRecursively() }
    }

    @Test
    fun tenSecondsWithSoundHaveEveryFrameInTimeAndInSync() = runBlocking {
        val markers = Markers()
        val hub = FrameHub(runtime)
        val folder = tempDir()
        val target = File(folder, "ten-seconds.mp4")
        SyntheticCamera(runtime, hub, width = 1280, height = 720, pattern = "black", observer = markers::onFrame)
            .use { camera ->
                val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                    MediaDestination.File(target.path),
                    RecordingRequest(audio = markers.audio()),
                    this,
                )
                // From the first frame, as the progress counts: building the encoders comes first.
                recording.awaitStarted()
                delay(3_000)
                markers.flash(camera)
                delay(2_000)
                val midway = recording.progress.value
                assertTrue(midway.frames in 120..170, "frames at 5 s: ${midway.frames}")
                assertTrue(midway.bytes > 0, "bytes at 5 s")
                assertTrue(abs(midway.recordedNanos - 5 * NANOS_PER_SECOND) < 400 * NANOS_PER_MILLI,
                    "recorded at 5 s: ${midway.recordedNanos}")
                assertEquals(AudioState.Recording, midway.audio)
                assertTrue(recording.level.value.peakDbfs > -6, "the tone's level: ${recording.level.value}")
                delay(5_000)
                assertTrue(recording.stop())

                val result = recording.await()

                val progress = result.progress
                assertEquals(target.path, (result.media.source as MediaSource.File).path)
                assertEquals(listOf("ten-seconds.mp4"), folder.list()!!.toList(), "no .part file left")
                val mp4 = Mp4Reader(target)
                val video = mp4.tracks.single { it.handler == "vide" }
                val sound = mp4.tracks.single { it.handler == "soun" }
                assertTrue(video.codec in setOf("avc1", "avc3"), video.codec)
                assertEquals("mp4a", sound.codec)
                assertEquals(1280 to 720, video.width to video.height)
                assertEquals(1280 to 720, result.width to result.height)
                assertEquals(progress.frames.toInt(), video.samples, "every frame sent is in the file")
                assertTrue(progress.droppedFrames <= progress.frames / 50, "dropped ${progress.droppedFrames}")
                checkVideoTiming(video, expectedSeconds = 10.0, label = "10 s")
                checkContinuousSound(sound, video)
                val error = markers.syncErrorNanos(runtime, target)
                println("10 s at 1280x720 with ${result.videoEncoder}: ${video.samples} frames, " +
                    "${progress.droppedFrames} dropped, ${progress.bytes} bytes, " +
                    "A/V offset ${error / 1000} µs")
                assertTrue(abs(error) < FRAME_NANOS, "A/V offset ${error / 1000} µs is a frame or more")
            }
    }

    @Test
    fun pausesAreCutOutAndBothStreamsKeepGoingUpAndInSync() = runBlocking {
        val markers = Markers()
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "paused.mp4")
        SyntheticCamera(runtime, hub, pattern = "black", observer = markers::onFrame).use { camera ->
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path), RecordingRequest(audio = markers.audio()), this)
            delay(2_000)
            assertTrue(recording.pause())
            assertTrue(recording.progress.value.paused)
            delay(2_000)
            assertTrue(recording.resume())
            delay(1_000)
            markers.flash(camera)
            delay(1_000)
            assertTrue(recording.pause())
            delay(1_000)
            assertTrue(recording.resume())
            delay(1_000)
            recording.stop()

            val result = recording.await()

            val mp4 = Mp4Reader(target)
            val video = mp4.tracks.single { it.handler == "vide" }
            val sound = mp4.tracks.single { it.handler == "soun" }
            assertEquals(result.progress.frames.toInt(), video.samples)
            checkVideoTiming(video, expectedSeconds = 5.0, label = "5 s around 3 s of pauses")
            checkContinuousSound(sound, video)
            val error = markers.syncErrorNanos(runtime, target)
            println("Paused twice: ${video.samples} frames over ${seconds(video)} s, A/V offset ${error / 1000} µs")
            assertTrue(abs(error) < FRAME_NANOS, "A/V offset after pauses ${error / 1000} µs")
        }
    }

    @Test
    fun cancellingMidWriteLeavesNoFile() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        SyntheticCamera(runtime, hub).use {
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(File(folder, "cancelled.mp4").path),
                RecordingRequest(audio = tone()),
                this,
            )
            withTimeout(5_000) { recording.progress.first { it.bytes > 0 } }

            recording.cancel()

            assertFailsWith<CancellationException> { recording.await() }
            assertEquals(emptyList(), folder.list()!!.toList(), "nothing left, not even a .part file")
        }
    }

    /**
     * The sound goes in as it was captured, and the file's edit list starts it past the encoder's
     * priming, with the roll group Apple's encoders write: Apple's players otherwise drop 2112
     * samples of their own and play the sound early (#756).
     */
    @Test
    fun theSoundTrackSkipsItsPrimingAsApplesPlayersExpect() = runBlocking {
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "primed.mp4")
        val encoder = assertIs<EncoderSupport.Supported>(EncoderCatalog(runtime).audio()).elements.first()
        SyntheticCamera(runtime, hub).use {
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path), RecordingRequest(audio = tone()), this)
            recording.awaitStarted()
            delay(1_000)
            assertTrue(recording.stop())
            recording.await()
        }
        val sound = Mp4Info.read(target.path)?.audio
        val edit = sound?.edits?.singleOrNull()
        assertEquals(EncoderCatalog.aacPrimingSamples(encoder).toLong(), edit?.mediaTime, "$encoder's priming is skipped")
        val boxes = String(target.readBytes(), Charsets.ISO_8859_1)
        assertTrue("sgpd" in boxes && "sbgp" in boxes && "roll" in boxes, "a roll group and its samples")
    }

    @Test
    fun stoppingAtOnceStillFinishesAFile() = runBlocking {
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "short.mp4")
        SyntheticCamera(runtime, hub).use {
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path), RecordingRequest(audio = tone()), this)
            withTimeout(5_000) { recording.progress.first { it.frames > 0 } }
            recording.stop()
            assertTrue(!recording.stop(), "a second stop does nothing")

            val result = recording.await()

            val video = Mp4Reader(target).tracks.single { it.handler == "vide" }
            assertEquals(result.progress.frames.toInt(), video.samples)
            assertTrue(video.samples >= 1)
            assertTrue(!recording.pause(), "a stopped recording doesn't pause")
        }
    }

    @Test
    fun anEncoderTheMachineLacksIsReportedBeforeAnythingIsWritten() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        val noVideoEncoders = EncoderCatalog(
            runtime.platform.os,
            { name -> name !in VideoCodec.entries.flatMap { EncoderCatalog(runtime).videoEncoders(it) } && runtime.hasElement(name) },
            "a test",
        )
        val failure = assertFailsWith<CaptureUnsupportedException> {
            VideoRecorder(runtime, hub, MediaIo(), noVideoEncoders).start(
                MediaDestination.File(File(folder, "none.mp4").path), RecordingRequest(), this)
        }
        assertIs<EncoderSupport.Unsupported>(failure.support)
        val noAac = EncoderCatalog(
            runtime.platform.os,
            { name -> name !in MediaRuntime.aacEncoders(runtime.platform.os) && runtime.hasElement(name) },
            "a test",
        )
        assertFailsWith<CaptureUnsupportedException> {
            VideoRecorder(runtime, hub, MediaIo(), noAac).start(
                MediaDestination.File(File(folder, "none.mp4").path), RecordingRequest(audio = tone()), this)
        }
        assertEquals(emptyList(), folder.list()!!.toList())

        // HEVC, for real: recorded where the machine encodes it, refused where it doesn't.
        val target = File(folder, "hevc.mp4")
        when (val hevc = EncoderCatalog(runtime).video(VideoCodec.HEVC)) {
            is EncoderSupport.Supported -> SyntheticCamera(runtime, hub).use {
                val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                    MediaDestination.File(target.path), RecordingRequest(VideoCodec.HEVC), this)
                delay(2_000)
                recording.stop()
                val result = recording.await()
                val video = Mp4Reader(target).tracks.single()
                assertTrue(video.codec in setOf("hvc1", "hev1"), video.codec)
                assertEquals(result.progress.frames.toInt(), video.samples)
                println("HEVC recorded with ${result.videoEncoder}: ${video.samples} frames")
            }
            is EncoderSupport.Unsupported -> {
                val refused = assertFailsWith<CaptureUnsupportedException> {
                    VideoRecorder(runtime, hub, MediaIo()).start(
                        MediaDestination.File(target.path), RecordingRequest(VideoCodec.HEVC), this)
                }
                assertEquals(hevc, refused.support)
                assertTrue(!target.exists())
                println("HEVC is unsupported here: ${hevc.message}")
            }
            EncoderSupport.NotImplemented -> error("HEVC is implemented")
        }
    }

    @Test
    fun aRecordingIntoAPathStartsStopsAtItsLimitsAndLeavesNothingWhenCancelled() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        SyntheticCamera(runtime, hub, pattern = "snow").use {
            val recorder = VideoRecorder(runtime, hub, MediaIo())
            val timed = File(folder, "timed.mp4")
            val byTime = recorder.record(
                timed.path, RecordingRequest(audio = tone(), maxDurationNanos = 2 * NANOS_PER_SECOND), this)
            byTime.awaitStarted()
            assertTrue(byTime.progress.value.frames >= 1, "recording once started")
            val timedResult = withTimeout(10_000) { byTime.await() }
            assertTrue(timedResult.progress.reachedLimit)
            assertEquals(timed.path, (timedResult.media.source as MediaSource.File).path)
            val timedVideo = Mp4Reader(timed).tracks.single { it.handler == "vide" }
            println("Stopped at 2 s: video ${seconds(timedVideo)} s, ${timedVideo.samples} frames")
            assertTrue(seconds(timedVideo) in 1.9..2.001, "${seconds(timedVideo)} s")

            val sized = File(folder, "sized.mp4")
            val limit = 600_000L
            val bySize = recorder.record(sized.path, RecordingRequest(audio = tone(), maxBytes = limit), this)
            val sizedResult = withTimeout(30_000) { bySize.await() }
            println("Stopped short of $limit bytes at ${sized.length()} bytes, " +
                "${sizedResult.progress.recordedNanos / NANOS_PER_MILLI} ms")
            assertTrue(sizedResult.progress.reachedLimit)
            assertTrue(sized.length() <= limit, "${sized.length()} bytes")
            assertTrue(sized.length() > limit / 3, "${sized.length()} bytes")
            Mp4Reader(sized).tracks.single { it.handler == "vide" }

            val cancelled = File(folder, "cancelled.mp4")
            val given = recorder.record(cancelled.path, RecordingRequest(audio = tone()), this)
            given.awaitStarted()
            withTimeout(5_000) { given.progress.first { it.bytes > 0 } }
            given.cancel()
            assertFailsWith<CancellationException> { given.await() }
            assertTrue(!cancelled.exists(), "nothing left at the path")
        }
    }

    @Test
    fun eachAacEncoderPrimesAsTheRecorderAllowsFor() {
        val encoders = MediaRuntime.aacEncoders(runtime.platform.os).filter(runtime::hasElement)
        assertTrue(encoders.isNotEmpty())
        // Half a second of silence, then a tone: well clear of the stream's start, which some
        // encoders trim and so fade in.
        val onset = 24_000
        val perBuffer = 480
        val pcm = ShortArray(48_000 * AudioCapture.CHANNELS) { index ->
            val frame = index / AudioCapture.CHANNELS
            if (frame < onset) 0 else (sin(2 * PI * 1_000 * (frame - onset) / 48_000) * 0.8 * Short.MAX_VALUE).toInt().toShort()
        }
        for (encoder in encoders) {
            val file = File(tempDir(), "$encoder.mp4")
            runtime.pipeline(
                "appsrc name=in format=time ! audioconvert ! audioresample ! $encoder ! aacparse ! mp4mux ! " +
                    "filesink name=file",
            ).use { pipeline ->
                pipeline.set("in", "caps", AudioCapture.CAPS)
                pipeline.set("file", "location", file.path)
                assertTrue(pipeline.play())
                val source = pipeline.appSource("in")
                val shorts = perBuffer * AudioCapture.CHANNELS
                for (first in 0 until 48_000 step perBuffer) {
                    source.push(shorts * 2L, first * NANOS_PER_SECOND / 48_000, perBuffer * NANOS_PER_SECOND / 48_000) {
                        it.write(0, pcm, first * AudioCapture.CHANNELS, shorts)
                    }
                }
                source.endOfStream()
                assertEquals(PipelineEnd.EndOfStream, pipeline.awaitEnd(10 * NANOS_PER_SECOND))
            }
            // Where the tone first plays, as a player plays it: at its running time.
            val bindings = testBindings(runtime)
            var playsAt = -1L
            runtime.pipeline(
                "filesrc name=file ! qtdemux ! decodebin ! audioconvert ! audioresample ! " +
                    "audio/x-raw,format=S16LE,channels=1,rate=48000,layout=interleaved ! " +
                    "appsink name=out sync=false",
            ).use { pipeline ->
                pipeline.set("file", "location", file.path)
                assertTrue(pipeline.play())
                val sink = pipeline.appSink("out")
                while (playsAt < 0) {
                    val sample = sink.pull(5 * NANOS_PER_SECOND) ?: break
                    sample.use { s ->
                        val samples = s.read { data, size -> data.getShortArray(0, (size / 2).toInt()) }
                        val first = samples.indexOfFirst { abs(it.toInt()) > 4_000 }
                        if (first >= 0) playsAt = runningTime(runtime, bindings, s) + first * NANOS_PER_SECOND / 48_000
                    }
                }
            }
            assertTrue(playsAt >= 0, "$encoder: no tone decoded")
            val primed = (playsAt * 48_000 / NANOS_PER_SECOND).toInt() - onset
            println("$encoder plays its sound $primed samples late")
            val expected = EncoderCatalog.aacPrimingSamples(encoder)
            assertTrue(abs(primed - expected) <= 32, "$encoder: the sound plays $primed samples late, not $expected")
        }
    }

    @Test
    fun eachVideoEncoderPlaysEachFrameWhenItWasStamped() {
        val catalog = EncoderCatalog(runtime)
        val width = 320
        val height = 240
        for (codec in VideoCodec.entries) {
            for (encoder in catalog.videoEncoders(codec).filter(runtime::hasElement)) {
                val file = File(tempDir(), "$encoder.mp4")
                val black = ByteArray(width * height * 4) { if (it % 4 == 3) -1 else 0 }
                val white = ByteArray(width * height * 4) { -1 }
                // VideoToolbox can fail a frame once (#725): as the recorder does, it gets a second go.
                val encoded = (1..2).firstNotNullOf { attempt -> runtime.pipeline(
                    "appsrc name=in format=time ! videoconvert ! $encoder name=enc ! ${codec.parser} ! " +
                        "mp4mux ! filesink name=file",
                ).use { pipeline ->
                    pipeline.set("in", "caps", "video/x-raw,format=BGRA,width=$width,height=$height,framerate=30/1")
                    pipeline.set("file", "location", file.path)
                    Recording.encoderSettings(encoder, 500_000, 30.0).forEach { (name, value) ->
                        pipeline.set("enc", name, value)
                    }
                    assertTrue(pipeline.play())
                    val source = pipeline.appSource("in")
                    // A second of black, then white from 1 s.
                    repeat(60) { index ->
                        val pixels = if (index < 30) black else white
                        source.push(pixels.size.toLong(), index * NANOS_PER_SECOND / 30, NANOS_PER_SECOND / 30) {
                            it.write(0, pixels, 0, pixels.size)
                        }
                    }
                    source.endOfStream()
                    val end = pipeline.awaitEnd(30 * NANOS_PER_SECOND)
                    if (end is PipelineEnd.Failed && attempt == 1) {
                        println("$encoder failed once, as #725 saw, and goes again: ${end.message}")
                        null
                    } else {
                        end
                    }
                } }
                assertEquals(PipelineEnd.EndOfStream, encoded)
                val bindings = testBindings(runtime)
                var firstPlays = -1L
                var whitePlays = -1L
                runtime.pipeline(
                    "filesrc name=file ! qtdemux ! decodebin ! videoconvert ! videoscale ! " +
                        "video/x-raw,format=GRAY8,width=16,height=12 ! appsink name=out sync=false",
                ).use { pipeline ->
                    pipeline.set("file", "location", file.path)
                    assertTrue(pipeline.play())
                    val sink = pipeline.appSink("out")
                    while (whitePlays < 0) {
                        val sample = sink.pull(5 * NANOS_PER_SECOND) ?: break
                        sample.use {
                            val at = runningTime(runtime, bindings, it)
                            if (firstPlays < 0) firstPlays = at
                            val mean = it.read { data, size -> data.getByteArray(0, size.toInt()) }
                                .map { b -> b.toInt() and 0xFF }.average()
                            if (mean > 128) whitePlays = at
                        }
                    }
                }
                println("$encoder: the first frame plays at ${firstPlays / 1000} µs, the first white one at " +
                    "${whitePlays / 1000} µs, stamped 0 and 1000000")
                assertTrue(abs(firstPlays) < NANOS_PER_MILLI, "$encoder's first frame plays at $firstPlays")
                assertTrue(abs(whitePlays - NANOS_PER_SECOND) < NANOS_PER_MILLI, "$encoder's first white frame plays at $whitePlays")
            }
        }
    }

    @Test
    fun aMicrophoneThatWontOpenLeavesAVideoWithoutSound() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        val target = File(folder, "silent.mp4")
        SyntheticCamera(runtime, hub).use {
            val missing = AudioInput("filesrc", mapOf("location" to File(folder, "no-microphone").path))
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path), RecordingRequest(audio = missing), this)
            delay(1_500)
            recording.stop()

            val result = recording.await()

            assertIs<AudioState.Failed>(result.progress.audio)
            val tracks = Mp4Reader(target).tracks
            assertEquals(listOf("vide"), tracks.map { it.handler })
            assertTrue(tracks.single().samples > 20)
            println("A microphone that won't open: ${result.progress.audio}")
        }
    }

    @Test
    fun aMicrophoneLostPartwayEndsTheSoundAndTheVideoGoesOn() = runBlocking {
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "lost-microphone.mp4")
        SyntheticCamera(runtime, hub).use {
            // A second of sound, then the source ends, as an unplugged microphone's does.
            val lost = AudioInput("audiotestsrc is-live=true wave=sine num-buffers=100 samplesperbuffer=480")
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path), RecordingRequest(audio = lost), this)
            delay(3_000)
            recording.stop()

            val result = recording.await()

            assertIs<AudioState.Failed>(result.progress.audio)
            val mp4 = Mp4Reader(target)
            val video = mp4.tracks.single { it.handler == "vide" }
            val sound = mp4.tracks.single { it.handler == "soun" }
            assertTrue(seconds(video) > 2.5, "video ${seconds(video)} s")
            assertTrue(seconds(sound) in 0.5..1.2, "sound ${seconds(sound)} s")
        }
    }

    @Test
    fun aCameraThatStopsGivingFramesStillLeavesAFinishedFile() = runBlocking {
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "lost-camera.mp4")
        SyntheticCamera(runtime, hub).use { camera ->
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path), RecordingRequest(audio = tone()), this)
            delay(1_500)
            camera.delivering = false
            delay(1_000)
            recording.stop()

            val result = recording.await()

            val video = Mp4Reader(target).tracks.single { it.handler == "vide" }
            assertEquals(result.progress.frames.toInt(), video.samples)
            assertTrue(video.samples in 30..55, "${video.samples} frames from 1.5 s")
        }
    }

    @Test
    fun aCameraWithNoFrameFailsAndLeavesNothing() = runBlocking {
        val folder = tempDir()
        val recording = VideoRecorder(runtime, FrameHub(runtime), MediaIo()).start(
            MediaDestination.File(File(folder, "nothing.mp4").path),
            RecordingRequest(firstFrameTimeoutMillis = 300),
            this,
        )
        assertFailsWith<IllegalStateException> { recording.await() }
        assertEquals(emptyList(), folder.list()!!.toList())
    }

    @Test
    fun aRecordingWithoutSoundHasOneTrackAndMirrorsAsThePreview() = runBlocking {
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "mirrored.mp4")
        SyntheticCamera(runtime, hub, width = 320, height = 240).use {
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path),
                RecordingRequest(geometry = CaptureGeometry(90, mirrored = true)),
                this,
            )
            delay(1_000)
            recording.stop()

            val result = recording.await()

            val video = Mp4Reader(target).tracks.single()
            assertEquals("vide", video.handler)
            assertEquals(240 to 320, video.width to video.height, "turned upright")
            assertEquals(AudioState.None, result.progress.audio)
            checkMirroredLikeThePreview(target)
        }
    }

    @Test
    fun anEncoderThatFailsPartwayStartsAgainAndTheFileGoesOnInSync() = runBlocking {
        val markers = Markers()
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "failed-once.mp4")
        val first = firstH264Encoder(runtime)
        // The encoder fails on its sixth frame, as VideoToolbox did (#725); its second go works.
        val faults = EncoderFaults { encoder, attempt -> if (encoder == first && attempt == 0) 6 else null }
        SyntheticCamera(runtime, hub, pattern = "black", observer = markers::onFrame).use { camera ->
            val recording = VideoRecorder(runtime, hub, MediaIo(), faults = faults).start(
                MediaDestination.File(target.path), RecordingRequest(audio = markers.audio()), this)
            recording.awaitStarted()
            withTimeout(5_000) { recording.progress.first { it.encoderFailures.isNotEmpty() } }
            delay(1_500)
            markers.flash(camera)
            delay(1_500)
            recording.stop()

            val result = recording.await()

            val progress = result.progress
            println("Failed once: ${progress.encoderFailures}")
            assertEquals(1, progress.encoderFailures.size)
            assertTrue(progress.encoderFailures.single().startsWith(first), progress.encoderFailures.single())
            assertEquals(first, result.videoEncoder, "the same encoder went on")
            assertEquals(VideoCodec.H264, result.videoCodec)
            val mp4 = Mp4Reader(target)
            val video = mp4.tracks.single { it.handler == "vide" }
            assertEquals(listOf("avc1"), video.sampleEntries, "one encoder's stream")
            val sound = mp4.tracks.single { it.handler == "soun" }
            checkGoesOn(target, video, progress, label = "$first failed once")
            checkContinuousSound(sound, video)
            val error = markers.syncErrorNanos(runtime, target)
            println("After $first started again: A/V offset ${error / 1000} µs")
            assertTrue(abs(error) < FRAME_NANOS, "A/V offset after the encoder started again ${error / 1000} µs")
        }
    }

    @Test
    fun anEncoderThatFailsTwiceBeforeAnyVideoGivesWayToTheNextOne() = runBlocking {
        val choices = EncoderCatalog(runtime).videoChoices(VideoCodec.H264)
        if (choices.size < 2) {
            println("Only ${choices.map { it.element }} encodes H.264 here: there's no next encoder to go on")
            return@runBlocking
        }
        val first = choices[0].element
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "failed-twice.mp4")
        // It fails on its first frame both times, before anything is in the file.
        val faults = EncoderFaults { encoder, _ -> if (encoder == first) 1 else null }
        SyntheticCamera(runtime, hub, width = 320, height = 240).use {
            val recording = VideoRecorder(runtime, hub, MediaIo(), faults = faults).start(
                MediaDestination.File(target.path), RecordingRequest(audio = tone()), this)
            recording.awaitStarted()
            delay(2_000)
            recording.stop()

            val result = recording.await()

            val progress = result.progress
            println("Failed twice before any video: ${progress.encoderFailures}; went on with ${result.videoEncoder}")
            assertEquals(2, progress.encoderFailures.size)
            assertEquals(choices[1].element, result.videoEncoder)
            assertEquals(VideoCodec.H264, result.videoCodec)
            val video = Mp4Reader(target).tracks.single { it.handler == "vide" }
            assertEquals(listOf("avc1"), video.sampleEntries, "one encoder's stream")
            // The sound starts when the first frame was captured; the video when it took over.
            checkGoesOn(target, video, progress, label = "$first failed before any video", startsBy = NANOS_PER_SECOND)
        }
    }

    @Test
    fun aCodecWhoseEncodersFailBeforeAnyVideoFallsBackToH264() = runBlocking {
        val hevc = EncoderCatalog(runtime).videoChoices(VideoCodec.HEVC).filter { it.codec == VideoCodec.HEVC }
        // Where the machine has no HEVC encoder, one it claims to have won't start, which is a
        // failure before any video as well.
        val catalog = if (hevc.isEmpty()) {
            val claimed = EncoderCatalog(runtime).videoEncoders(VideoCodec.HEVC).first()
            EncoderCatalog(runtime.platform.os, { it == claimed || runtime.hasElement(it) }, "a test")
        } else {
            EncoderCatalog(runtime)
        }
        val failing = catalog.videoChoices(VideoCodec.HEVC).filter { it.codec == VideoCodec.HEVC }.map { it.element }
        if (catalog.video(VideoCodec.HEVC) !is EncoderSupport.Supported) {
            println("HEVC's parser is missing here: ${catalog.video(VideoCodec.HEVC)}")
            return@runBlocking
        }
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "fell-back.mp4")
        val faults = EncoderFaults { encoder, _ -> if (encoder in failing) 1 else null }
        SyntheticCamera(runtime, hub, width = 320, height = 240).use {
            val recording = VideoRecorder(runtime, hub, MediaIo(), catalog, faults).start(
                MediaDestination.File(target.path), RecordingRequest(VideoCodec.HEVC), this)
            recording.awaitStarted()
            delay(2_000)
            recording.stop()

            val result = recording.await()

            val progress = result.progress
            println("HEVC with ${if (hevc.isEmpty()) "a claimed" else "a failing"} $failing: " +
                "${progress.encoderFailures}; went on with ${result.videoEncoder}")
            assertEquals(2 * failing.size, progress.encoderFailures.size)
            assertEquals(VideoCodec.H264, result.videoCodec)
            val video = Mp4Reader(target).tracks.single()
            assertEquals(listOf("avc1"), video.sampleEntries)
            // Nothing was written before H.264 took over, so the video starts where it did.
            checkGoesOn(target, video, progress, label = "HEVC fell back to H.264", startsBy = NANOS_PER_SECOND)
        }
    }

    @Test
    fun anEncoderThatFailsTwiceAfterWritingVideoStopsAndKeepsWhatWasRecorded() = runBlocking {
        // Every H.264 encoder the machine has may go on, but only the one already in the file does.
        val only = firstH264Encoder(runtime)
        val hub = FrameHub(runtime)
        val target = File(tempDir(), "gave-out.mp4")
        // Its first go fails a second in; its second, half a second after it starts.
        val faults = EncoderFaults { encoder, attempt -> if (encoder == only) (if (attempt == 0) 30 else 15) else null }
        SyntheticCamera(runtime, hub, width = 320, height = 240).use {
            val recording = VideoRecorder(runtime, hub, MediaIo(), faults = faults).start(
                MediaDestination.File(target.path), RecordingRequest(audio = tone()), this)

            val result = withTimeout(10_000) { recording.await() }

            val progress = result.progress
            println("Gave out: ${progress.encoderFailures}, ${progress.recordedNanos / NANOS_PER_MILLI} ms kept")
            assertTrue(progress.stoppedByEncoder)
            assertEquals(2, progress.encoderFailures.size)
            assertEquals(only, result.videoEncoder)
            val video = Mp4Reader(target).tracks.single { it.handler == "vide" }
            assertEquals(listOf("avc1"), video.sampleEntries, "one encoder's stream")
            assertTrue(seconds(video) in 1.0..2.5, "${seconds(video)} s kept")
            checkGoesOn(target, video, progress, label = "$only gave out")
        }
    }

    @Test
    fun anEncoderThatNeverWorksFailsTheRecordingAndLeavesNothing() = runBlocking {
        val only = firstH264Encoder(runtime)
        val hub = FrameHub(runtime)
        val folder = tempDir()
        SyntheticCamera(runtime, hub, width = 320, height = 240).use {
            val recording = VideoRecorder(
                runtime, hub, MediaIo(), onlyEncoder(only), EncoderFaults { _, _ -> 1 },
            ).start(MediaDestination.File(File(folder, "never.mp4").path), RecordingRequest(audio = tone()), this)

            val failure = assertFailsWith<IllegalStateException> { withTimeout(10_000) { recording.await() } }

            println("Never worked: ${failure.message}")
            assertTrue(failure.message.orEmpty().contains(only), failure.message)
            assertEquals(emptyList(), folder.list()!!.toList())
        }
    }

    /** The machine's catalog, but with [encoder] its only video encoder. */
    private fun onlyEncoder(encoder: String): EncoderCatalog {
        val others = VideoCodec.entries.flatMap { EncoderCatalog(runtime).videoEncoders(it) } - encoder
        return EncoderCatalog(runtime.platform.os, { it !in others && runtime.hasElement(it) }, "a test")
    }

    /**
     * Checks a file whose encoder failed and was replaced, or gave out: its video starts playing
     * by [startsBy], from the first frame recorded unless told otherwise, its timestamps go up,
     * the only gap is the replacement's, the frames sent to the encoders that failed are all that's
     * missing, no more than [MAX_LOST_FRAMES] for each, and every frame decodes.
     */
    private fun checkGoesOn(
        file: File,
        video: Mp4Reader.Track,
        progress: RecordingProgress,
        label: String,
        startsBy: Long = FRAME_NANOS,
    ) {
        video.decodeTimes.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "$label: decode times go up") }
        val presentation = video.presentationNanos.sorted()
        presentation.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "$label: a presentation time twice") }
        val longest = presentation.zipWithNext().maxOf { (a, b) -> b - a }
        val missing = progress.frames - video.samples
        val (decoded, firstPlays) = decode(file, video)
        println("$label: ${video.samples} of ${progress.frames} frames in the file, the first playing at " +
            "${firstPlays / NANOS_PER_MILLI} ms, longest gap ${longest / NANOS_PER_MILLI} ms, " +
            "${progress.droppedFrames} dropped, ${progress.lostFrames} lost to failed encoders")
        assertTrue(
            firstPlays in 0 until startsBy,
            "$label: the first frame plays at ${firstPlays / NANOS_PER_MILLI} ms",
        )
        assertTrue(longest < 500 * NANOS_PER_MILLI, "$label: a gap of ${longest / NANOS_PER_MILLI} ms")
        assertEquals(progress.lostFrames, missing, "$label: frames sent to the encoders that failed are all that's missing")
        val failures = progress.encoderFailures.size
        assertTrue(
            progress.lostFrames <= MAX_LOST_FRAMES * failures,
            "$label: ${progress.lostFrames} frames lost to $failures failed encoders",
        )
        assertEquals(video.samples, decoded, "$label: every frame decodes")
    }

    /**
     * How many video frames [file]'s [video] track decodes to, through FFmpeg's decoders, and when
     * the first plays.
     */
    private fun decode(file: File, video: Mp4Reader.Track): Pair<Int, Long> {
        // FFmpeg's decoders, which every test machine has, check the file itself; a hardware
        // decoder decodebin might pick loads its driver into the test.
        val decoder = when (video.sampleEntries.first()) {
            "avc1" -> "h264parse ! avdec_h264"
            else -> "h265parse ! avdec_h265"
        }
        runtime.pipeline(
            "filesrc name=file ! qtdemux ! $decoder ! videoconvert ! video/x-raw,format=GRAY8 ! " +
                "appsink name=out sync=false",
        ).use { pipeline ->
            pipeline.set("file", "location", file.path)
            assertTrue(pipeline.play())
            val sink = pipeline.appSink("out")
            val bindings = testBindings(runtime)
            var count = 0
            var firstPlays = -1L
            while (true) {
                val sample = sink.pull(5 * NANOS_PER_SECOND) ?: break
                sample.use { if (firstPlays < 0) firstPlays = runningTime(runtime, bindings, it) }
                count++
            }
            assertEquals(PipelineEnd.EndOfStream, pipeline.awaitEnd(5 * NANOS_PER_SECOND), "decoding ${file.name}")
            return count to firstPlays
        }
    }

    /**
     * Checks [video]'s timestamps: strictly increasing in decode order, no presentation time
     * twice, about [expectedSeconds] long at the camera's 30 fps, and no gap between frames
     * longer than a dropped frame would leave.
     */
    private fun checkVideoTiming(video: Mp4Reader.Track, expectedSeconds: Double, label: String) {
        video.decodeTimes.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "$label: decode times go up") }
        val presentation = video.presentationNanos.sorted()
        presentation.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "$label: a presentation time twice") }
        val span = (presentation.last() - presentation.first()).toDouble() / NANOS_PER_SECOND
        val fps = (presentation.size - 1) / span
        val longest = presentation.zipWithNext().maxOf { (a, b) -> b - a }
        println("$label: ${presentation.size} frames over $span s, $fps fps, longest gap ${longest / NANOS_PER_MILLI} ms")
        assertTrue(abs(seconds(video) - expectedSeconds) < 0.3, "$label: ${seconds(video)} s")
        assertTrue(abs(fps - 30) < 1.0, "$label: $fps fps")
        assertTrue(longest < 2.5 * FRAME_NANOS, "$label: a gap of ${longest / NANOS_PER_MILLI} ms")
    }

    /** Checks that [sound] is AAC frames end to end with no gap, and about as long as [video]. */
    private fun checkContinuousSound(sound: Mp4Reader.Track, video: Mp4Reader.Track) {
        val frame = 1024L * sound.timescale / 48_000
        val gaps = sound.decodeTimes.zipWithNext().withIndex()
            .filter { (_, pair) -> pair.second - pair.first != frame }
            .map { (index, pair) -> "${pair.second - pair.first} at ${index * 1024 / 48} ms" }
        assertEquals(emptyList(), gaps, "AAC frames back to back")
        assertTrue(abs(seconds(sound) - seconds(video)) < 0.15, "sound ${seconds(sound)} s, video ${seconds(video)} s")
    }

    private fun seconds(track: Mp4Reader.Track): Double = track.duration.toDouble() / track.timescale

    /**
     * Decodes the first frame of [file] and checks it against the camera's own frame turned a
     * quarter clockwise and mirrored: videotestsrc's SMPTE bars run left to right, so after that
     * they run top to bottom in the same order, which a wrong turn or mirror reverses.
     */
    private fun checkMirroredLikeThePreview(file: File) {
        val decoded = decodeFirstFrame(file, 24, 32)
        val reference = decodeFirstFrame(null, 32, 24)
        // Shown (x, y) comes from frame (y, x) under a quarter turn and a mirror: a transpose.
        var error = 0L
        var opposite = 0L
        for (y in 0 until 32) {
            for (x in 0 until 24) {
                val shown = decoded[y * 24 + x].toInt() and 0xFF
                error += abs(shown - (reference[x * 32 + y].toInt() and 0xFF))
                opposite += abs(shown - (reference[(23 - x) * 32 + (31 - y)].toInt() and 0xFF))
            }
        }
        val mean = error.toDouble() / (24 * 32)
        val wrong = opposite.toDouble() / (24 * 32)
        assertTrue(mean < 12, "mirrored video vs. the preview's: mean error $mean")
        assertTrue(wrong > mean * 2, "the opposite diagonal matches as well ($wrong vs $mean)")
    }

    /** The first frame of [file], or of videotestsrc's SMPTE bars where null, as grey, scaled to [width] x [height]. */
    private fun decodeFirstFrame(file: File?, width: Int, height: Int): ByteArray {
        val source = if (file == null) {
            "videotestsrc num-buffers=1 pattern=smpte ! video/x-raw,width=320,height=240"
        } else {
            "filesrc name=file ! qtdemux ! decodebin"
        }
        runtime.pipeline(
            "$source ! videoconvert ! videoscale ! video/x-raw,format=GRAY8,width=$width,height=$height ! " +
                "appsink name=out sync=false",
        ).use { pipeline ->
            if (file != null) pipeline.set("file", "location", file.path)
            assertTrue(pipeline.play())
            val sample = pipeline.appSink("out").pull(10 * NANOS_PER_SECOND) ?: error("Nothing decoded")
            return sample.use { s -> s.read { data, size -> data.getByteArray(0, size.toInt()) } }
        }
    }

    private fun tone() = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")

    /**
     * The first H.264 encoder this machine has. Where it has none, fails as a recording here does,
     * with the [CaptureUnsupportedException] that names what to install.
     */
    private fun firstH264Encoder(runtime: MediaRuntime): String {
        val catalog = EncoderCatalog(runtime)
        val support = catalog.video(VideoCodec.H264)
        if (support !is EncoderSupport.Supported) throw CaptureUnsupportedException(support)
        return catalog.videoChoices(VideoCodec.H264).first().element
    }

    private fun tempDir(): File = Files.createTempDirectory("video-recorder-test").toFile().also { made += it }

    /**
     * A flash and a tone that start together partway through a recording, and where each was
     * captured, so the file's sync can be measured: the frame that first shows the flash and the
     * sample that first holds the tone should be as far apart in the file as they were captured.
     */
    private class Markers {
        /** When the first white frame was captured, or -1. */
        @Volatile
        var whiteAt = -1L

        /** When the first loud sample was captured, or -1. */
        @Volatile
        var loudAt = -1L

        /** The microphone's pipeline, to turn the tone up. */
        @Volatile
        var microphone: MediaPipeline? = null

        /** A silent tone that [flash] turns up. */
        fun audio() = AudioInput(
            "audiotestsrc is-live=true wave=sine freq=1000 volume=0 samplesperbuffer=480",
            onStarted = { microphone = it },
            onCaptured = { capture, samples ->
                if (loudAt < 0) {
                    val first = samples.indexOfFirst { abs(it.toInt()) > LOUD }
                    if (first >= 0) loudAt = capture + (first / 2) * NANOS_PER_SECOND / 48_000
                }
            },
        )

        /** Watches the camera's frames for the first white one. */
        fun onFrame(sample: MediaSample, captureNanos: Long) {
            if (whiteAt >= 0) return
            if (centreLuma(sample) > 128) whiteAt = captureNanos
        }

        /** Turns the picture white and the tone up, at about the same moment. */
        fun flash(camera: SyntheticCamera) {
            camera.set("pattern", "white")
            microphone!!.set("mic", "volume", "0.8")
        }

        /**
         * How much later the flash plays than the tone in [file], less how much later it was
         * captured: 0 for a file in perfect sync.
         */
        fun syncErrorNanos(runtime: MediaRuntime, file: File): Long {
            check(whiteAt >= 0 && loudAt >= 0) { "The markers weren't captured" }
            val bindings = testBindings(runtime)
            var whitePlays = -1L
            var loudPlays = -1L
            runtime.pipeline(
                "filesrc name=file ! qtdemux name=d " +
                    "d.video_0 ! queue ! decodebin ! videoconvert ! videoscale ! " +
                    "video/x-raw,format=GRAY8,width=16,height=9 ! appsink name=v sync=false " +
                    "d.audio_0 ! queue ! decodebin ! audioconvert ! audioresample ! " +
                    "audio/x-raw,format=S16LE,channels=1,rate=48000,layout=interleaved ! " +
                    "appsink name=a sync=false",
            ).use { pipeline ->
                pipeline.set("file", "location", file.path)
                check(pipeline.play())
                val video = pipeline.appSink("v")
                val audio = pipeline.appSink("a")
                var videoDone = false
                var audioDone = false
                while (!videoDone || !audioDone) {
                    // Each waits long enough that only the end of the file returns nothing.
                    if (!videoDone) {
                        val sample = video.pull(5 * NANOS_PER_SECOND)
                        if (sample == null) videoDone = true
                        sample?.use {
                            if (whitePlays < 0) {
                                val mean = it.read { data, size -> data.getByteArray(0, size.toInt()) }
                                    .map { b -> b.toInt() and 0xFF }.average()
                                if (mean > 128) whitePlays = runningTime(runtime, bindings, it)
                            }
                        }
                    }
                    if (!audioDone) {
                        val sample = audio.pull(5 * NANOS_PER_SECOND)
                        if (sample == null) audioDone = true
                        sample?.use {
                            if (loudPlays < 0) {
                                val samples = it.read { data, size -> data.getShortArray(0, (size / 2).toInt()) }
                                val first = samples.indexOfFirst { s -> abs(s.toInt()) > LOUD }
                                if (first >= 0) {
                                    loudPlays = runningTime(runtime, bindings, it) +
                                        first * NANOS_PER_SECOND / 48_000
                                }
                            }
                        }
                    }
                }
            }
            check(whitePlays >= 0) { "The flash isn't in the file" }
            check(loudPlays >= 0) { "The tone isn't in the file" }
            println("Flash captured ${(whiteAt - loudAt) / 1000} µs after the tone, plays " +
                "${(whitePlays - loudPlays) / 1000} µs after it")
            return (whitePlays - loudPlays) - (whiteAt - loudAt)
        }

        /** The mean of the BGRA frame's centre pixel's channels. */
        private fun centreLuma(sample: MediaSample): Int {
            val format = VideoFormat.parse(sample.caps) ?: return 0
            val offset = ((format.height / 2L) * format.width + format.width / 2) * 4
            val pixel = sample.read { data, _ -> data.getByteArray(offset, 3) }
            return pixel.sumOf { it.toInt() and 0xFF } / 3
        }

        private companion object {
            /** A sample this loud is the tone, not silence. */
            const val LOUD = 8_000
        }
    }

    private companion object {
        /** A frame at the camera's 30 fps. */
        const val FRAME_NANOS = 33_333_333L

        /**
         * The most frames sent to each encoder that failed and never reaching the file: the one it
         * failed on, those it held, and those queued before it.
         */
        const val MAX_LOST_FRAMES = 12L
    }
}
