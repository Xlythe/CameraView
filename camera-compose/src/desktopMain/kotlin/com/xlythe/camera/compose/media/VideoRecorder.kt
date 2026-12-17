package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.Media
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MediaSource
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.Mp4Priming
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** What a recording asks for. */
internal data class RecordingRequest(
    /** The video codec. */
    val codec: VideoCodec = VideoCodec.H264,
    /** How the preview shows the frames, which the video keeps to in its pixels. */
    val geometry: CaptureGeometry = CaptureGeometry(),
    /** Where the sound comes from, or null to record none. */
    val audio: AudioInput? = null,
    /** The sound's processor, gain and mute, which the app may change while it records. */
    val audioControls: AudioControls = AudioControls(),
    /** The video's bit rate in bits a second, or null to pick one from its size and rate. */
    val bitRate: Int? = null,
    /**
     * How many frames may wait for the encoder before new ones are dropped, so a slow encoder
     * costs frames rather than memory. Each is a reference to a camera buffer, not a copy.
     */
    val maxQueuedFrames: Int = 3,
    /** How long the recording waits for the camera's first frame before failing. */
    val firstFrameTimeoutMillis: Long = 3_000,
    /** How long it waits for the first sound before going on without any. */
    val audioStartTimeoutMillis: Long = 3_000,
    /** The longest the video may run, pauses left out, after which it stops; null for no limit. */
    val maxDurationNanos: Long? = null,
    /** The largest the file may grow, after which it stops short of it; null for no limit. */
    val maxBytes: Long? = null,
    /** Where it was recorded, written as the movie's location once it's finished, or null. */
    val location: GeoLocation? = null,
    /**
     * The capture time from which frames are recorded, on the capture clock, or null for the
     * moment the recording is asked for: earlier, for frames its feed kept from before then.
     */
    val fromNanos: Long? = null,
    /**
     * The capture time at which the recording stops by itself, on the capture clock, or null to
     * record until it's stopped.
     */
    val untilNanos: Long? = null,
    /**
     * How many times slower than it happened the video plays: above 1 for slow motion, whose
     * frames are spread out that much and which has no sound.
     */
    val slowdown: Double = 1.0,
    /** The steady rate the video's frames are stamped at, or null for the camera's own. */
    val frameRate: Int? = null,
)

/** Where a recording's sound stands. */
internal sealed interface AudioState {
    /** None was asked for. */
    data object None : AudioState

    /** The source started; no sound has come yet. */
    data object Starting : AudioState

    /** Sound is being recorded. */
    data object Recording : AudioState

    /**
     * The source didn't start, gave nothing, or failed partway, as an unplugged microphone does;
     * the video goes on without sound from then on. [reason] is GStreamer's.
     */
    data class Failed(
        /** Why. */
        val reason: String,
    ) : AudioState
}

/** How far a recording has got. */
internal data class RecordingProgress(
    /** How much has been recorded, pauses left out, in nanoseconds. */
    val recordedNanos: Long = 0,
    /** The bytes in the file so far, or handed to it where the OS hasn't written them yet. */
    val bytes: Long = 0,
    /** Frames sent to the encoder. */
    val frames: Long = 0,
    /**
     * Frames dropped because the encoder was behind, because they didn't match the first, or
     * because they came while a failed encoder was being replaced.
     */
    val droppedFrames: Long = 0,
    /**
     * Frames sent to video encoders that failed which never reached the file: those each held,
     * and those queued before it, when it failed. Counted in [frames] too.
     */
    val lostFrames: Long = 0,
    /** Sound buffers sent to the encoder. */
    val audioBuffers: Long = 0,
    /** Whether the recording is paused. */
    val paused: Boolean = false,
    /** Where the sound stands. */
    val audio: AudioState = AudioState.None,
    /** Whether the recording stopped itself at its longest duration or largest size. */
    val reachedLimit: Boolean = false,
    /**
     * Why each video encoder that failed, or didn't start, did, oldest first. The recording went
     * on after each where an encoder was left that could; see [stoppedByEncoder].
     */
    val encoderFailures: List<String> = emptyList(),
    /**
     * Whether the recording stopped itself because the encoder that made the file's video failed
     * again, and no other may go on in the file. What it recorded before is kept.
     */
    val stoppedByEncoder: Boolean = false,
)

/** Makes video encoders fail on purpose, for tests, as an OS encoder can partway through a file. */
internal fun interface EncoderFaults {
    /**
     * The encoded frame, counted from 1, on which [encoder]'s [attempt], counted from 0, fails,
     * or null for none.
     */
    fun failAt(encoder: String, attempt: Int): Int?

    companion object {
        /** No failures: every recording outside tests. */
        val NONE: EncoderFaults = EncoderFaults { _, _ -> null }
    }
}

/** A finished recording. */
internal class RecordingResult(
    /** Where it was written, which the caller closes. */
    val media: Media,
    /** When its first frame was captured, on the capture clock: the video's zero. */
    val startedAtNanos: Long,
    /** The video's width, in pixels. */
    val width: Int,
    /** The video's height, in pixels. */
    val height: Int,
    /** The encoder that made the end of the video: the first tried, unless another took over. */
    val videoEncoder: String,
    /**
     * What the video is encoded as: what was asked for, unless its encoders all failed before any
     * video was written and H.264's took over.
     */
    val videoCodec: VideoCodec,
    /** How far it got when it ended. */
    val progress: RecordingProgress,
)

/**
 * Records the frames [hub] hands on, and sound from a microphone, into MP4 through the OS's own
 * encoders, written by [io], which leaves nothing behind when a recording fails or is cancelled.
 *
 * Frames and sound are captured in pipelines of their own, both on the system clock, and each
 * buffer is restamped from its capture time by a [RecordingTimeline] before it's encoded, so the
 * two line up however late either arrives, pauses are cut out, and timestamps only go up. Frames
 * reach the encoder as references to the camera's buffers, not copies; sound is copied, as it's
 * processed on the way.
 *
 * The video encoder runs in a pipeline of its own, apart from the muxer's, so one that fails
 * partway, as VideoToolbox's can, is started again while the file goes on, once; frames captured
 * meanwhile are dropped. Before any video is in the file, the next encoder the catalog lists
 * takes over from one that fails twice, in H.264 where the codec asked for has none left. After,
 * only the encoder that made the file's video goes on in it: Apple's decoders stop where a track
 * switches to another encoder's stream. Where it fails again, the recording stops and keeps what
 * it has.
 */
internal class VideoRecorder(
    /** The media runtime. */
    private val runtime: MediaRuntime,
    /** The live camera's frames. */
    private val hub: FrameHub,
    /** Writes the file. */
    private val io: MediaIo,
    /** What the machine can encode. */
    private val catalog: EncoderCatalog = EncoderCatalog(runtime),
    /** Encoder failures to make on purpose, for tests. */
    private val faults: EncoderFaults = EncoderFaults.NONE,
) {
    /**
     * Starts recording to [destination] in [scope], whose end cancels it.
     *
     * @throws CaptureUnsupportedException at once, before anything is opened or written, where
     *   the machine can't encode [request]'s codec, or its sound where it asks for sound
     */
    fun start(
        destination: MediaDestination,
        request: RecordingRequest,
        scope: CoroutineScope,
    ): Recording = prepare(request).also { recording ->
        recording.start(scope) { produce ->
            io.writeFile(destination, MimeType.MP4, MediaOrientation.NORMAL, produce = produce)
        }
    }

    /**
     * Starts recording into a new file at [path], for a caller that writes its destination
     * itself, in [scope], whose end cancels it. Nothing is left at [path] where the recording
     * fails or is cancelled.
     *
     * @throws CaptureUnsupportedException as [start] does
     */
    fun record(
        path: String,
        request: RecordingRequest,
        scope: CoroutineScope,
        frames: FrameFeed = hub,
    ): Recording =
        prepare(request, frames).also { recording ->
            recording.start(scope) { produce ->
                try {
                    produce(path)
                } catch (e: Throwable) {
                    File(path).delete()
                    throw e
                }
                Media(MediaSource.File(path), MimeType.MP4, MediaOrientation.NORMAL, release = null)
            }
        }

    /** A recording of [request] from [frames], once the machine is known to encode it. */
    private fun prepare(request: RecordingRequest, frames: FrameFeed = hub): Recording {
        val video = catalog.video(request.codec)
        if (video !is EncoderSupport.Supported) throw CaptureUnsupportedException(video)
        val audio = request.audio?.let {
            val support = catalog.audio()
            if (support !is EncoderSupport.Supported) throw CaptureUnsupportedException(support)
            support.elements.first()
        }
        return Recording(
            runtime, frames, request, catalog.videoChoices(request.codec), audio, catalog.direct3d,
            faults, request.fromNanos ?: runtime.clockNanos(),
        )
    }
}

/**
 * One recording, from [start] until its file is finished, it fails, or it's cancelled. Its
 * controls may be called from any thread.
 */
internal class Recording(
    /** The media runtime. */
    private val runtime: MediaRuntime,
    /** The frames it records: the live camera's, or a motion photo's clip's. */
    private val hub: FrameFeed,
    /** What was asked for. */
    private val request: RecordingRequest,
    /** The video encoders it may use, in the order it tries them; the first is what was asked for. */
    private val choices: List<VideoEncoderChoice>,
    /** The AAC encoder element, or null when no sound was asked for. */
    private val audioEncoder: String?,
    /**
     * Whether frames for Media Foundation's encoders are converted and turned on the GPU, through
     * Direct3D 11, and reach the encoder in GPU memory, as those encoders take them.
     */
    private val direct3d: Boolean,
    /** Encoder failures to make on purpose, for tests. */
    private val faults: EncoderFaults,
    /** When the recording was asked to start, on the capture clock. */
    requestedAt: Long,
) {
    /** Guards everything below that the camera's, the sound's and the recording's threads share. */
    private val lock = Any()

    /** Turns capture times into the file's timestamps. */
    private val timeline = RecordingTimeline(requestedAt, request.slowdown, request.frameRate)

    /** The muxing pipeline, once it's built, until it's closed. */
    private var muxer: MediaPipeline? = null

    /** The video encoder at work; null while a failed one is replaced, and once closed. */
    private var encoding: Encoding? = null

    /** How many times each encoder has been started. Used on the recording's coroutine only. */
    private val attempts = mutableMapOf<VideoEncoderChoice, Int>()

    /**
     * The encoder whose video is in the file, once any has gone in: only it may go on, so the
     * track is one encoder's stream.
     */
    @Volatile
    private var muxedChoice: VideoEncoderChoice? = null

    /** The encoder last started, which made the end of the video so far. */
    @Volatile
    private var lastChoice: VideoEncoderChoice = choices.first()

    /** Whether the file's video has been ended. */
    private var videoEnded = false

    /** The encoder's sound input, while sound is going in. */
    private var audioSource: AppSource? = null

    /** The caps of the first frame, which every frame recorded has. */
    private var caps: String? = null

    /** [caps] at the rate the frames are stamped at, which the encoder is told. */
    private var stampedCaps: String? = null

    /** The camera's frame rate. */
    private var fps = DEFAULT_FPS

    /** A frame's nominal duration, from the camera's rate. */
    private var frameNanos = DEFAULT_FRAME_NANOS

    /**
     * How many sample frames of priming the AAC encoder puts before the first sound, which the
     * finished file's edit list skips.
     */
    private val primingFrames = audioEncoder?.let(EncoderCatalog::aacPrimingSamples) ?: 0

    /** The capture time of the last frame seen, recorded or not. */
    private var lastFrameCapture = -1L

    /** Where the last sound buffer seen ended, on the capture clock. */
    private var lastAudioCaptureEnd = -1L

    /** Whether the end of stream has gone into the encoder: nothing more goes in. */
    private var ending = false

    /** Whether the encoder has been closed. */
    private var closed = false

    /** Written under [lock]; read by anyone. */
    private val mutableProgress = MutableStateFlow(
        RecordingProgress(audio = if (audioEncoder == null) AudioState.None else AudioState.Starting))

    /** How far the recording has got, updated with each frame and a few times a second. */
    val progress: StateFlow<RecordingProgress> = mutableProgress.asStateFlow()

    /** Written on the sound thread. */
    private val mutableLevel = MutableStateFlow(AudioLevel.NONE)

    /** How loud the last sound buffer recorded was. */
    val level: StateFlow<AudioLevel> = mutableLevel.asStateFlow()

    /**
     * The encoded video and sound let into the muxer, in bytes, and how many buffers: what the
     * file holds besides its index. Written on the two streaming threads under [budgetLock].
     */
    private var muxedBytes = 0L

    /** The buffers counted in [muxedBytes]. */
    private var muxedBuffers = 0L

    /** Guards [muxedBytes] and [muxedBuffers], apart from [lock], which a streaming thread mustn't take. */
    private val budgetLock = Any()

    /** What writing the location adds to the finished file, which the byte limit leaves room for. */
    private val locationBytes = request.location?.let(Mp4Location::bytesFor)?.toLong() ?: 0L

    /**
     * Set once a buffer would take the file past [RecordingRequest.maxBytes]: it and every one
     * after it are dropped, and the recording stops.
     */
    @Volatile
    private var budgetSpent = false

    /** The probe that counts the sound going into the muxer, held while the muxer runs. */
    private var probes: List<PadProbe> = emptyList()

    /** The video's size once known: the first frame's crop, shrunk and turned upright. */
    @Volatile
    private var size = 0 to 0

    /** The recording's work, which finishes with its result. */
    private lateinit var job: Deferred<RecordingResult>

    /** Completes once the first frame has gone to the encoder, or with why none will. */
    private val started = CompletableDeferred<Unit>()

    /** Pauses: frames and sound until [resume] are left out. False where it can't. */
    fun pause(): Boolean = synchronized(lock) {
        timeline.pause(runtime.clockNanos()).also { if (it) publish { copy(paused = true) } }
    }

    /** Resumes after [pause]. False where it isn't paused. */
    fun resume(): Boolean = synchronized(lock) {
        timeline.resume(runtime.clockNanos()).also { if (it) publish { copy(paused = false) } }
    }

    /**
     * Stops: nothing captured from now on is recorded, and the file is finished once what was
     * captured before has been encoded. [await] then returns it. False where it already stopped.
     */
    fun stop(): Boolean = synchronized(lock) { timeline.stop(runtime.clockNanos()) }

    /** Gives the recording up: nothing is left of its file, and [await] throws the cancellation. */
    fun cancel() = job.cancel()

    /** The finished recording, or the reason there's none. */
    suspend fun await(): RecordingResult = job.await()

    /**
     * Returns once the recording is recording: its first frame has gone to the encoder.
     *
     * @throws Exception why it never will, as [await] would
     */
    suspend fun awaitStarted() = started.await()

    /**
     * Starts the recording's work in [scope], writing through [write]. A failed recording ends
     * itself and reports through [await], without failing [scope]; the end of [scope] cancels it.
     */
    internal fun start(
        scope: CoroutineScope,
        write: suspend (produce: suspend (String) -> Unit) -> Media,
    ) {
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        job = scope.async(supervisor + Dispatchers.IO) {
            val media = write { path ->
                run(path)
                request.location?.let { withContext(Dispatchers.IO) { Mp4Location.tag(File(path), it) } }
            }
            val (width, height) = size
            val last = lastChoice
            val zero = synchronized(lock) { timeline.startedAt }
            RecordingResult(media, zero, width, height, last.element, last.codec, progress.value)
        }
        job.invokeOnCompletion { cause ->
            supervisor.complete()
            if (cause != null) {
                started.completeExceptionally(cause)
            } else {
                started.complete(Unit)
            }
        }
    }

    /** Records into the file at [path] until the recording stops, fails or is cancelled. */
    private suspend fun run(path: String) = coroutineScope {
        request.untilNanos?.let { until -> synchronized(lock) { timeline.stop(until) } }
        val first = hub.awaitNewest(request.firstFrameTimeoutMillis)
            ?: throw IllegalStateException("The camera gave no frame")
        val firstCaps: String
        val format: VideoFormat
        first.use {
            firstCaps = it.sample.caps
            format = it.format ?: throw IllegalStateException("Not a raw video frame: $firstCaps")
        }
        val sound = request.audio?.let { input ->
            try {
                AudioCapture.start(runtime, input)
            } catch (e: Exception) {
                // No microphone, or one that won't open: the video goes on without sound.
                synchronized(lock) { failAudio(e.message ?: "The sound source didn't start") }
                null
            }
        }
        var muxed = false
        try {
            readFirstFrame(firstCaps, format)
            val pipeline = runtime.pipeline(muxDescription(sound != null))
            try {
                pipeline.set("file", "location", path)
                if (sound != null) pipeline.set("audio", "caps", AudioCapture.CAPS)
                probes = listOfNotNull(
                    if (sound != null) runtime.probeBuffers(pipeline, "aparse", ::admit) else null,
                )
                check(pipeline.play()) { "The muxer didn't start: ${reason(pipeline.awaitEnd(0))}" }
                val input = pipeline.appSource("video")
                synchronized(lock) {
                    muxer = pipeline
                    audioSource = if (sound != null) pipeline.appSource("audio") else null
                }
                val video = VideoInput(this, input, format)
                var frames: AutoCloseable? = null
                val pump = sound?.let { launch(Dispatchers.IO) { pumpAudio(it) } }
                try {
                    startNext(video, why = null)
                    frames = hub.subscribe(::onFrame)
                    supervise(pipeline, video, path, startedAt = runtime.clockNanos())
                    muxed = true
                } finally {
                    frames?.close()
                    val last = synchronized(lock) {
                        closed = true
                        encoding.also { encoding = null }
                    }
                    withContext(NonCancellable) {
                        pump?.cancelAndJoin()
                        last?.let { retire(it, into = null) }
                    }
                    synchronized(lock) {
                        muxer = null
                        audioSource = null
                    }
                    publishBytes(path)
                }
            } finally {
                pipeline.close()
                probes = emptyList()
            }
        } finally {
            sound?.close()
        }
        // mp4mux writes nothing about the encoder's priming, so the file says it as Apple's and
        // Android's encoders do, and every player skips it: Apple's players otherwise drop 2112
        // samples of their own, whatever the encoder's priming.
        if (muxed && sound != null) Mp4Priming.mark(path, primingFrames.toLong())
    }

    /**
     * Reads what every encoder needs from the first frame: the video's size, its crop shrunk and
     * turned upright, its frame rate, and the caps every frame recorded has.
     */
    private fun readFirstFrame(caps: String, format: VideoFormat) {
        val geometry = request.geometry
        val crop = geometry.cropIn(format.width, format.height, even = true)
        size = geometry.upright(geometry.scaledSize(crop, even = true))
        val steady = request.frameRate
        fps = steady?.toDouble() ?: format.framesPerSecond ?: DEFAULT_FPS
        frameNanos = (NANOS_PER_SECOND / fps).roundToLong()
        // The encoder's caps say the rate the frames are stamped at, not the camera's.
        val stamped = if (steady == null) caps else caps.replace(FRAMERATE, "framerate=$steady/1")
        synchronized(lock) {
            this.caps = caps
            stampedCaps = stamped
        }
    }

    /** The muxing pipeline: the encoders' video, and sound encoded here, into an MP4 file. */
    private fun muxDescription(withSound: Boolean): String {
        val queue = "queue max-size-buffers=0 max-size-bytes=0 max-size-time=$MUX_QUEUE_NANOS"
        // The muxer's pads are asked for by name: the video's caps aren't known when the pipeline
        // is linked, so mp4mux can't tell from them which pad it needs.
        val video = "mp4mux name=mux ! filesink name=file " +
            "appsrc name=video format=time handle-segment-change=true ! $queue ! mux.video_0"
        if (!withSound) return video
        return "$video appsrc name=audio format=time ! audioconvert ! audioresample ! " +
            "$audioEncoder ! aacparse name=aparse ! $queue ! mux.audio_0"
    }

    /**
     * [choice]'s pipeline: the camera's frames cropped, shrunk and turned, then encoded and
     * handed out as mp4mux takes them. Where [failAt] isn't null, a test's identity fails on that
     * encoded frame, as an encoder that fails partway does.
     */
    private fun encodingDescription(choice: VideoEncoderChoice, format: VideoFormat, failAt: Int?): String {
        val geometry = request.geometry
        val crop = geometry.cropIn(format.width, format.height, even = true)
        val scaled = geometry.scaledSize(crop, even = true)
        val turn = if (direct3d && choice.element.startsWith("mf")) {
            "d3d11upload ! d3d11convert video-direction=${geometry.direction} ! " +
                "video/x-raw(memory:D3D11Memory),format=NV12"
        } else {
            "videoflip video-direction=${geometry.direction} ! videoconvert"
        }
        val fault = failAt?.let { " ! identity error-after=$it" }.orEmpty()
        return "appsrc name=video format=time ! queue max-size-buffers=2 max-size-bytes=0 " +
            "max-size-time=0 ! videoconvert ! ${geometry.videocrop(crop, format.width, format.height)}" +
            "${geometry.videoscale(crop, scaled)} ! $turn ! ${choice.element} name=enc$fault ! " +
            "${choice.codec.parser} ! ${choice.codec.muxCaps} ! " +
            "appsink name=encoded sync=false enable-last-sample=false"
    }

    /**
     * Starts the next encoder that may go on, after [why] the last one failed, or the first where
     * [why] is null. Where none is left, a file that has video stops there and keeps it, and one
     * without fails.
     */
    private fun startNext(video: VideoInput, why: String?) {
        var failure = why
        while (true) {
            val last = failure
            synchronized(lock) {
                if (last != null) publish { copy(encoderFailures = encoderFailures + last) }
                if (ending) {
                    // The recording was ending anyway: what the failed encoder made is the end.
                    endVideo(video.input)
                    return
                }
            }
            val next = nextChoice()
            if (next == null) {
                giveOut(last ?: "No video encoder")
                return
            }
            try {
                startEncoding(video, next)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = "${next.element} didn't start: ${e.message}"
            }
        }
    }

    /**
     * The next encoder to try: the first started fewer than [MAX_ATTEMPTS] times, and once there's
     * video in the file, the one that made it.
     */
    private fun nextChoice(): VideoEncoderChoice? {
        val muxed = muxedChoice
        return choices.firstOrNull {
            attempts.getOrDefault(it, 0) < MAX_ATTEMPTS && (muxed == null || it == muxed)
        }
    }

    /**
     * Ends the recording for [why] its last encoder failed, with no other left: a file with video
     * keeps it and stops; one without fails.
     */
    private fun giveOut(why: String) {
        if (muxedChoice == null) throw IllegalStateException("The recording failed: $why")
        synchronized(lock) {
            if (timeline.stop(runtime.clockNanos())) publish { copy(stoppedByEncoder = true) }
        }
    }

    /**
     * Starts [choice] encoding the camera's frames from now on into [video]'s file.
     *
     * @throws Exception where it won't start
     */
    private fun startEncoding(video: VideoInput, choice: VideoEncoderChoice) {
        val attempt = attempts.getOrDefault(choice, 0)
        attempts[choice] = attempt + 1
        val description = encodingDescription(choice, video.format, faults.failAt(choice.element, attempt))
        val pipeline = runtime.pipeline(description)
        try {
            pipeline.set("video", "caps", synchronized(lock) { stampedCaps }.orEmpty())
            val (width, height) = size
            val bitRate = request.bitRate ?: defaultBitRate(width, height, fps, choice.codec)
            encoderSettings(choice.element, bitRate, fps).forEach { (name, value) ->
                pipeline.set("enc", name, value)
            }
            check(pipeline.play()) { "It refused to play: ${reason(pipeline.awaitEnd(0))}" }
        } catch (e: Throwable) {
            pipeline.close()
            throw e
        }
        val started = Encoding(choice, pipeline)
        started.forwarder = video.scope.launch(Dispatchers.IO) { forward(started, video.input) }
        synchronized(lock) {
            encoding = started
            lastChoice = choice
        }
    }

    /**
     * Hands [encoding]'s video into the file as it comes, until its stream ends or it's retired.
     * Its end ends the file's video only where the recording is ending: an encoder that failed
     * can end its stream too, and the next one goes on in the file.
     */
    private suspend fun forward(encoding: Encoding, into: AppSource) {
        val sink = encoding.pipeline.appSink("encoded")
        while (coroutineContext.isActive) {
            val sample = sink.pull(TICK_NANOS)
            if (sample == null) {
                if (!runtime.isEndOfStream(encoding.pipeline, "encoded")) continue
                synchronized(lock) { if (ending) endVideo(into) }
                return
            }
            sample.use { handOver(it, encoding, into) }
        }
    }

    /**
     * Puts one encoded frame into the file as the encoder made it, unless it would take the file
     * past its size.
     */
    private fun handOver(sample: MediaSample, encoding: Encoding, into: AppSource) {
        if (!admit(runtime.bytesOf(sample))) return
        if (into.push(sample) == GstConstants.FLOW_OK) {
            muxedChoice = encoding.choice
            encoding.muxed++
        }
    }

    /**
     * Stops [retired]: where [into] isn't null, what it encoded before it failed goes into the
     * file first. Then its pipeline is closed.
     */
    private suspend fun retire(retired: Encoding, into: AppSource?) {
        withContext(NonCancellable) { retired.forwarder.cancelAndJoin() }
        if (into != null) {
            val sink = retired.pipeline.appSink("encoded")
            while (true) {
                val sample = sink.pull(0) ?: break
                sample.use { handOver(it, retired, into) }
            }
        }
        retired.pipeline.close()
    }

    /** Ends the file's video, once. Called under [lock]. */
    private fun endVideo(into: AppSource) {
        if (videoEnded) return
        videoEnded = true
        into.endOfStream()
    }

    /**
     * Watches the muxer and the encoder until the file is finished: replaces an encoder that
     * fails, ends the streams once the recording has stopped and what was captured before has
     * come in, gives up on sound that never comes, and counts the file's bytes. Returns once the
     * muxer has written the file's index.
     */
    private suspend fun supervise(pipeline: MediaPipeline, video: VideoInput, path: String, startedAt: Long) {
        var endedAt = -1L
        var lastBytes = 0L
        while (true) {
            when (val end = pipeline.awaitEnd(TICK_NANOS)) {
                PipelineEnd.EndOfStream -> return
                is PipelineEnd.Failed -> throw failure(end)
                PipelineEnd.TimedOut -> Unit
            }
            coroutineContext.ensureActive()
            synchronized(lock) { encoding }?.let { current ->
                val why = when (val end = current.pipeline.awaitEnd(0)) {
                    is PipelineEnd.Failed -> reason(end)
                    // Its own end, which only the recording's ending asks for.
                    PipelineEnd.EndOfStream -> if (synchronized(lock) { ending }) null else "It ended its stream"
                    PipelineEnd.TimedOut -> null
                }
                if (why != null) {
                    synchronized(lock) { if (encoding === current) encoding = null }
                    retire(current, video.input)
                    // No frame goes to it once it isn't the encoding, and its video is all in.
                    synchronized(lock) {
                        publish { copy(lostFrames = lostFrames + current.sent - current.muxed) }
                    }
                    startNext(video, "${current.choice.element}: $why")
                }
            }
            val now = runtime.clockNanos()
            if (now - lastBytes > BYTES_EVERY_NANOS) {
                publishBytes(path)
                lastBytes = now
            }
            synchronized(lock) {
                if (budgetSpent && timeline.stop(now)) publish { copy(reachedLimit = true) }
                if (progress.value.audio == AudioState.Starting &&
                    now - startedAt > request.audioStartTimeoutMillis * NANOS_PER_MILLI) {
                    failAudio("No sound came from the source")
                }
                if (timeline.isStopped && !ending && drained(now)) {
                    if (progress.value.frames == 0L) {
                        throw IllegalStateException("The camera gave no frame to record")
                    }
                    ending = true
                    endedAt = now
                    // The encoder drains into the file and ends its video; with none, it ends here.
                    val current = encoding
                    if (current != null) current.source.endOfStream() else endVideo(video.input)
                    audioSource?.endOfStream()
                    audioSource = null
                }
            }
            if (endedAt >= 0 && now - endedAt > FINISH_TIMEOUT_NANOS) {
                throw IllegalStateException("The encoder didn't finish the file in time")
            }
        }
    }

    /**
     * Whether what was captured before the stop has come in: a frame and a sound captured after it
     * have arrived, or long enough has passed that what's still to come never will.
     */
    private fun drained(now: Long): Boolean {
        val stoppedAt = timeline.stoppedAt
        val video = lastFrameCapture >= stoppedAt || now - stoppedAt > DRAIN_NANOS
        val audio = audioSource == null || lastAudioCaptureEnd >= stoppedAt ||
            now - stoppedAt > DRAIN_NANOS
        return video && audio
    }

    /** Takes a frame from the camera's thread. */
    private fun onFrame(frame: CameraFrame) {
        synchronized(lock) {
            if (muxer == null || closed || ending) return
            lastFrameCapture = maxOf(lastFrameCapture, frame.captureNanos)
            if (frame.sample.caps != caps) {
                if (!timeline.isStopped) publish { copy(droppedFrames = droppedFrames + 1) }
                return
            }
            val timestamp = timeline.video(frame.captureNanos) ?: return
            val maxDuration = request.maxDurationNanos
            if (maxDuration != null && timestamp + frameNanos > maxDuration) {
                // This frame would run past the limit: the recording ends just before it.
                timeline.stop(frame.captureNanos)
                publish { copy(reachedLimit = true) }
                return
            }
            val current = encoding
            if (current == null) {
                // A failed encoder is being replaced.
                publish { copy(droppedFrames = droppedFrames + 1) }
                return
            }
            if (runtime.queuedBuffers(current.pipeline, "video") >= request.maxQueuedFrames) {
                publish { copy(droppedFrames = droppedFrames + 1) }
                return
            }
            val flow = runtime.pushRestamped(current.pipeline, "video", frame.sample, timestamp, frameNanos)
            if (flow != GstConstants.FLOW_OK) {
                // The encoder has failed or ended; supervise() reads why from its bus.
                publish { copy(droppedFrames = droppedFrames + 1) }
                return
            }
            current.sent++
            publish {
                copy(frames = frames + 1, recordedNanos = timeline.recordedNanos(frameNanos))
            }
            started.complete(Unit)
        }
    }

    /**
     * What each encoder needs to start: where its video goes and the scope its forwarding runs
     * in, and the camera's format.
     */
    private class VideoInput(
        /** The recording's scope, where each encoder's forwarding runs. */
        val scope: CoroutineScope,
        /** Where the file's video goes in: the muxer's appsrc. */
        val input: AppSource,
        /** The camera's frames' format. */
        val format: VideoFormat,
    )

    /** One encoder's turn at the video: its pipeline, from the camera's frames to encoded video. */
    private class Encoding(
        /** The encoder. */
        val choice: VideoEncoderChoice,
        /** Its pipeline, which the recording closes. */
        val pipeline: MediaPipeline,
    ) {
        /** Where the camera's frames go in. */
        val source: AppSource = pipeline.appSource("video")

        /** Hands its video into the file, until its stream ends or it's retired. */
        lateinit var forwarder: Job

        /** The camera's frames sent to it. Guarded by the recorder's lock. */
        var sent = 0L

        /**
         * Its encoded frames that went into the file. Counted by its [forwarder], then by
         * [retire] once that has stopped.
         */
        var muxed = 0L
    }

    /**
     * Whether an encoded buffer of [bytes] may go into the muxer: always, unless it would take the
     * file, with the index the muxer writes at the end, past [RecordingRequest.maxBytes]. From
     * then on nothing more goes in, so the file stops short of the limit however fast the encoder
     * writes, and the supervisor stops the recording. Called on the streaming threads.
     */
    private fun admit(bytes: Long): Boolean = synchronized(budgetLock) {
        val maxBytes = request.maxBytes
        if (budgetSpent) return false
        if (maxBytes != null) {
            val index = INDEX_BYTES + locationBytes + INDEX_BYTES_PER_BUFFER * (muxedBuffers + 1)
            if (muxedBytes + bytes + index > maxBytes) {
                budgetSpent = true
                return false
            }
        }
        muxedBytes += bytes
        muxedBuffers++
        true
    }

    /**
     * Reads sound from [sound] until cancelled, and sends it on to the encoder in the order it was
     * captured. A buffer waits while what becomes of it isn't known yet: before the first frame
     * has come, which a camera's latency can hold back behind the sound captured with it, and
     * while paused, for a buffer holding sound captured after now, which a resume would keep.
     */
    private suspend fun pumpAudio(sound: AudioCapture) {
        val controls = request.audioControls
        controls.processor?.onAudioStarted(AudioCapture.SAMPLE_RATE, AudioCapture.CHANNELS)
        val waiting = ArrayDeque<CapturedAudio>()
        try {
            while (coroutineContext.isActive) {
                val captured = try {
                    sound.pull(TICK_NANOS)
                } catch (e: IllegalStateException) {
                    synchronized(lock) { failAudio(e.message ?: "The sound source failed") }
                    return
                }
                if (captured != null) waiting.addLast(captured)
                while (waiting.isNotEmpty() && isDecided(waiting.first())) {
                    waiting.removeFirst().use { take(it, controls) }
                }
                // Before the first frame, only the newest sound is worth keeping.
                while (waiting.size > MAX_WAITING_BUFFERS) waiting.removeFirst().close()
            }
        } finally {
            waiting.forEach(CapturedAudio::close)
            controls.processor?.onAudioStopped()
        }
    }

    /** Whether [captured] can be placed in the recording now, as no pause or resume can change it. */
    private fun isDecided(captured: CapturedAudio): Boolean = synchronized(lock) {
        when {
            closed || ending || timeline.isStopped -> true
            timeline.startedAt < 0 -> false
            !timeline.isPaused -> true
            else -> captured.captureNanos + durationOf(captured) <= runtime.clockNanos()
        }
    }

    /** How long [captured] lasts, from its size. */
    private fun durationOf(captured: CapturedAudio): Long {
        val bytes = captured.sample.read { _, size -> size }
        return bytes / AudioCapture.FRAME_BYTES * NANOS_PER_SECOND / AudioCapture.SAMPLE_RATE
    }

    /** Restamps, processes and sends on one sound buffer. */
    private fun take(captured: CapturedAudio, controls: AudioControls) {
        val samples = captured.sample.read { data, size -> data.getShortArray(0, (size / 2).toInt()) }
        val frames = samples.size / AudioCapture.CHANNELS
        if (frames == 0) return
        val count = frames * AudioCapture.CHANNELS
        val duration = frames * NANOS_PER_SECOND / AudioCapture.SAMPLE_RATE
        request.audio?.onCaptured?.invoke(captured.captureNanos, samples)
        val pieces = synchronized(lock) {
            if (closed || ending || audioSource == null) return
            lastAudioCaptureEnd = captured.captureNanos + duration
            if (progress.value.audio == AudioState.Starting) publish { copy(audio = AudioState.Recording) }
            timeline.audio(captured.captureNanos, frames, AudioCapture.SAMPLE_RATE)
        }
        if (pieces.isEmpty()) return
        controls.apply(samples, count)
        mutableLevel.value = AudioLevel.of(samples, 0, count)
        synchronized(lock) {
            for (piece in pieces) {
                val source = audioSource ?: return
                if (closed || ending) return
                val offset = piece.first * AudioCapture.CHANNELS
                val length = piece.count * AudioCapture.CHANNELS
                val flow = source.push(length * 2L, piece.timestampNanos, piece.durationNanos) {
                    it.write(0, samples, offset, length)
                }
                if (flow == GstConstants.FLOW_OK) publish {
                    copy(audioBuffers = audioBuffers + 1, recordedNanos = timeline.recordedNanos(frameNanos))
                }
            }
        }
    }

    /** Ends the sound, keeping the video going, for [reason]. Called under [lock]. */
    private fun failAudio(reason: String) {
        if (progress.value.audio is AudioState.Failed) return
        audioSource?.let { if (!closed && !ending) it.endOfStream() }
        audioSource = null
        publish { copy(audio = AudioState.Failed(reason)) }
    }

    /**
     * Publishes the file's size: what's on disk, or what the encoders have handed the muxer
     * where the OS hasn't written that yet, as it holds a small file's first few kilobytes.
     */
    private fun publishBytes(path: String) {
        val written = File(path).length()
        val handed = synchronized(budgetLock) { muxedBytes }
        synchronized(lock) { publish { copy(bytes = maxOf(written, handed)) } }
    }

    /** Updates the progress. Called under [lock]. */
    private inline fun publish(change: RecordingProgress.() -> RecordingProgress) {
        mutableProgress.value = mutableProgress.value.change()
    }

    /**
     * The error for a failed pipeline: an [IOException] where writing the file failed, which
     * [MediaIo] turns into the kind of failure it was, such as a full disk.
     */
    private fun failure(end: PipelineEnd.Failed): Exception {
        val reason = reason(end)
        return if (end.details.orEmpty().contains("GstFileSink")) {
            IOException(reason)
        } else {
            IllegalStateException("The recording failed: $reason")
        }
    }

    private fun reason(end: PipelineEnd): String = when (end) {
        is PipelineEnd.Failed -> listOfNotNull(end.message, end.details).joinToString(": ")
        else -> "no reason given"
    }

    companion object {
        /**
         * How many times each encoder is started at most: once, and once more after it fails, as
         * VideoToolbox's can fail on a frame once and then work.
         */
        private const val MAX_ATTEMPTS = 2

        /** How often the supervisor wakes, and how long a sound read waits. */
        private const val TICK_NANOS = 50_000_000L

        /** How often the file's size is read. */
        private const val BYTES_EVERY_NANOS = 250_000_000L

        /** How long after a stop the recording waits for what was captured before it. */
        private const val DRAIN_NANOS = 500_000_000L

        /**
         * The most a file takes besides its buffers and their index entries: its file type and
         * movie headers, and each track's headers and codec setup.
         */
        private const val INDEX_BYTES = 16L * 1024

        /**
         * The most a file's index takes for each buffer: its size, its time and its time's offset,
         * and a share of its chunk's place in the file.
         */
        private const val INDEX_BYTES_PER_BUFFER = 24L

        /** The most sound buffers that wait for the first frame: a second, at 10 ms a buffer. */
        private const val MAX_WAITING_BUFFERS = 100

        /** How long the encoder may take to finish the file once its streams have ended. */
        private const val FINISH_TIMEOUT_NANOS = 30_000_000_000L

        /**
         * How much encoded video and sound the muxer may hold while it waits for the other stream,
         * as it does until a microphone's first sound arrives.
         */
        private const val MUX_QUEUE_NANOS = 5_000_000_000L

        /** The rate assumed for a camera whose caps don't state one. */
        private const val DEFAULT_FPS = 30.0

        /** A frame's duration at [DEFAULT_FPS]. */
        private const val DEFAULT_FRAME_NANOS = 33_333_333L

        /** Nanoseconds in a second. */
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** Nanoseconds in a millisecond. */
        private const val NANOS_PER_MILLI = 1_000_000L

        /**
         * A bit rate for [width] x [height] at [fps]: 0.2 bits a pixel for H.264, which is
         * 12.4 Mbit/s at 1080p30 and 5.5 at 720p30, close to phones' camcorder profiles, and 60%
         * of that for HEVC.
         */
        fun defaultBitRate(width: Int, height: Int, fps: Double, codec: VideoCodec): Int {
            val h264 = width.toDouble() * height * fps * 0.2
            return (if (codec == VideoCodec.HEVC) h264 * 0.6 else h264).roundToInt()
        }

        /**
         * Settings for [encoder] to reach [bitRate] with a key frame every second, each in the
         * property and unit that encoder takes. Set after the pipeline's built, so a runtime
         * whose encoder lacks one skips it rather than failing.
         *
         * Frames are encoded in the order they're shown, as every encoder but VideoToolbox's does
         * by default: where an encoder fails partway, a frame held back for reordering would
         * leave one in the file that's shown out of turn, or after the movie's end.
         */
        fun encoderSettings(encoder: String, bitRate: Int, fps: Double): Map<String, String> {
            val kbps = (bitRate / 1000).toString()
            val gop = fps.roundToInt().coerceAtLeast(1).toString()
            return when {
                encoder.startsWith("vtenc_") -> mapOf(
                    "bitrate" to kbps, "max-keyframe-interval-duration" to "$NANOS_PER_SECOND",
                    "allow-frame-reordering" to "false")
                encoder.startsWith("mfh26") -> mapOf("bitrate" to kbps, "gop-size" to gop)
                encoder == "openh264enc" -> mapOf(
                    "bitrate" to bitRate.toString(), "rate-control" to "bitrate", "gop-size" to gop)
                encoder.startsWith("vah26") -> mapOf("bitrate" to kbps, "key-int-max" to gop)
                else -> emptyMap()
            }
        }
    }
}

/** A framerate field in GStreamer caps, typed or not. */
private val FRAMERATE = Regex("""framerate=(\(fraction\))?\d+/\d+""")
