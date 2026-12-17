package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSLock
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The capture session's clock, which every buffer's timestamp is on. */
internal fun interface CaptureClock {
    /** Now, in nanoseconds. */
    fun nowNanos(): Long
}

/** Keeps the app running in the background while a recording finishes its file. */
internal fun interface BackgroundTasks {
    /** Asks for time to finish [name]; closing the result says it's done. */
    fun begin(name: String): AutoCloseable
}

/** Takes a camera's frames and a microphone's sound, from their own queues. */
internal interface SampleSink {
    /** Takes a frame, which stays the caller's: whatever's kept is copied or retained. */
    fun video(buffer: MediaBuffer)

    /** Takes a run of sound, which stays the caller's. */
    fun audio(buffer: MediaBuffer)
}

/** How a video is recorded. */
internal class MovieRequest(
    /** The frames' codec. */
    val codec: VideoCodec = VideoCodec.H264,
    /** The sound as the microphone gives it, or null for a video without sound. */
    val audio: AudioTrackFormat? = null,
    /** The frames' bit rate, or null for one that suits their size. */
    val bitRate: Int? = null,
    /** The frame rate the camera streams at, or the steady rate the frames are stamped at. */
    val frameRate: Double = 30.0,
    /**
     * How many times slower than it happened the video plays: above 1 for slow motion, whose
     * frames are spread out that much and which has no sound.
     */
    val slowdown: Double = 1.0,
    /** The steady rate the frames are stamped at, or null to stamp each when it was captured. */
    val steadyRate: Int? = null,
    /** How long the video may run, not counting pauses, or null for no limit. */
    val maxDurationNanos: Long? = null,
    /** How large its file may grow, or null for no limit. */
    val maxBytes: Long? = null,
    /** What the app adds to its metadata. */
    val metadata: CaptureMetadata = CaptureMetadata(),
    /**
     * The part of each frame to keep, in frame coordinates of the upright frames the data output
     * hands over, which [uprightRect] turns the viewfinder's visible frame into; null for all of
     * it.
     */
    val crop: Rect? = null,
    /**
     * The most pixels the video's shorter side may have, as the shared quality's lines say, or
     * null for the camera's own size. A smaller video stays as it is.
     */
    val lines: Int? = null,
    /** Whether buffers come live: see [MovieFormat.realTime]. */
    val realTime: Boolean = true,
    /** How long to wait for the camera's first frame before giving up, in milliseconds. */
    val firstFrameTimeoutMillis: Long = 5_000,
    /**
     * How long stopping waits for the buffers captured before it to arrive, in milliseconds,
     * before it finishes the file without them.
     */
    val drainTimeoutMillis: Long = 1_000,
)

/** Where a recording stands, as #675's RecordingState says it. */
internal enum class MovieState {
    /** Waiting for the camera's first frame. */
    STARTING,

    /** Recording. */
    RECORDING,

    /** Paused, recording nothing until it's resumed. */
    PAUSED,

    /** Asked to end, at a limit or interrupted, and finishing its file. */
    STOPPING,

    /** Ended, however it did. */
    ENDED,
}

/** How far a recording has got. */
internal data class MovieProgress(
    /** Frames written. */
    val frames: Long = 0,
    /** Frames the encoder wasn't ready for, and so dropped. */
    val droppedFrames: Long = 0,
    /** The file's size, as last read. */
    val bytes: Long = 0,
    /** How long it has recorded for, not counting pauses. */
    val recordedNanos: Long = 0,
    /** Whether it ended at its duration or size limit. */
    val reachedLimit: Boolean = false,
    /** Whether the system interrupted it, as a call or the app leaving the screen does. */
    val interrupted: Boolean = false,
)

/**
 * Records a camera's frames and a microphone's sound into QuickTime movies with AVAssetWriter,
 * through [io], so a recording that fails or is cancelled leaves nothing behind.
 *
 * AVAssetWriter rather than AVCaptureMovieFileOutput, which can't pause on iOS: the frames and
 * sound come from data outputs, stamped on the session's clock, and the recording restamps them
 * so a pause leaves no gap in the file and every timestamp goes up.
 *
 * QuickTime rather than MP4, as Apple's camera records: AVAssetWriter writes no location into an
 * MP4 file, and the tracks are the same H.264 or HEVC and AAC either way.
 */
internal class IosMovieRecorder(
    /** Clock that every buffer's timestamp is on. */
    private val clock: CaptureClock,
    /** Makes the files' writers. */
    private val writers: MovieWriters = AvfMovieWriters,
    /** Writes the files to their destinations. */
    private val io: MediaIo = MediaIo(),
    /** Keeps the app running while a file is finished. */
    private val background: BackgroundTasks = BackgroundTasks { AutoCloseable {} },
) {
    /** What a recording is written as. */
    val videoType: MimeType = MimeType.QUICKTIME

    /** Why [request] can't be recorded on this device, or null where it can. */
    fun unsupported(request: MovieRequest): IosCaptureFailure? =
        if (writers.supports(request.codec)) null
        else IosCaptureFailure.Unsupported("${request.codec.label} video")

    /**
     * Starts recording to [destination] in [scope], whose end cancels it, and returns at once:
     * hand the recording the camera's frames and the microphone's sound.
     *
     * @throws IosCaptureException where the device can't record [request].
     */
    fun start(
        destination: MediaDestination,
        request: MovieRequest,
        scope: CoroutineScope,
    ): IosRecording {
        unsupported(request)?.let { throw IosCaptureException(it) }
        val recording = IosRecording(clock, writers, request, background, scope)
        recording.launch { produce ->
            io.writeFile(destination, videoType, MediaOrientation.NORMAL, produce = produce)
        }
        return recording
    }

    /**
     * Starts recording into a new file at [path], hands the recording to [connect] to send it
     * the camera's frames and the microphone's sound, and returns once the first frame is in
     * it, as #675's CameraCapture.startRecording does. Cancelling gives the recording up.
     */
    suspend fun startRecording(
        path: String,
        request: MovieRequest,
        scope: CoroutineScope,
        connect: (IosRecording) -> Unit,
    ): IosRecording {
        val recording = start(MediaDestination.File(path), request, scope)
        connect(recording)
        try {
            recording.awaitStarted()
        } catch (t: Throwable) {
            recording.cancel()
            throw t
        }
        return recording
    }
}

/**
 * One recording: takes the camera's frames and the microphone's sound from their queues, places
 * them on its [RecordingTimeline], and appends them to its [MovieWriter]. Its methods may be
 * called from any thread.
 */
internal class IosRecording internal constructor(
    /** The clock every buffer's timestamp is on. */
    private val clock: CaptureClock,
    /** Makes the file's writer, once the first frame says its size. */
    private val writers: MovieWriters,
    /** What was asked for. */
    private val request: MovieRequest,
    /** Keeps the app running while the file is finished. */
    private val background: BackgroundTasks,
    /** Where the recording runs. */
    private val scope: CoroutineScope,
) : SampleSink {
    /** Guards everything below that the camera's, the microphone's and callers' threads share. */
    private val lock = NSLock()

    /** The file being written, once [io] has named it. */
    private var path: String? = null

    /** Capture times to file times, from when the file was named. */
    private var timeline: RecordingTimeline? = null

    /** The file's writer, from the first frame. */
    private var writer: MovieWriter? = null

    /** Whether buffers are still taken: from the file's naming until the recording ends. */
    private var accepting = false

    /** Sound waiting until it's known whether it's in the recording, in the order it came. */
    private val waiting = ArrayDeque<MediaBuffer>()

    /** Whether a frame captured after the stop has come, so no earlier one is still to come. */
    private var videoPastStop = false

    /** Whether sound captured after the stop has come. */
    private var audioPastStop = false

    /** The pixels of each frame kept, from the first frame's size, or null for all of them. */
    private var crop: PixelRect? = null

    /** The file's bit rate, sound included, once its writer is open. */
    private var bitRate = 0

    /** The file time at which the file's size was last read. */
    private var bytesReadAt = -BYTES_EVERY_NANOS

    /** How long a frame lasts, from the camera's rate. */
    private val frameNanos = (NANOS_PER_SECOND / request.frameRate).roundToLong()

    /** Where it stands. */
    private val mutableState = MutableStateFlow(MovieState.STARTING)

    /** How far it has got. */
    private val mutableProgress = MutableStateFlow(MovieProgress())

    /** Completes once the first frame is in the file, or fails where the recording never starts. */
    private val started = CompletableDeferred<Unit>()

    /** Completes when the file is to be finished: with null, or with the error that ended it. */
    private val ending = CompletableDeferred<IosCaptureFailure?>()

    /** The recording's work: writing the file and handing it over, or why it couldn't. */
    private lateinit var job: Deferred<Result<Media>>

    /** Where it stands, as it changes. */
    val state: StateFlow<MovieState> = mutableState.asStateFlow()

    /** How far it has got, as it changes. */
    val progress: StateFlow<MovieProgress> = mutableProgress.asStateFlow()

    /** Runs the recording, which [write] hands a file to record into and then puts in place. */
    internal fun launch(write: suspend (produce: suspend (String) -> Unit) -> Media) {
        // A recording that fails returns why, rather than failing the scope it runs in.
        job = scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                Result.success(write { record(it) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                started.completeExceptionally(failure)
                Result.failure(failure)
            }
        }
        job.invokeOnCompletion { cause ->
            locked {
                accepting = false
                waiting.forEach { it.close() }
                waiting.clear()
            }
            if (!started.isCompleted) {
                started.completeExceptionally(
                    cause ?: IosCaptureException(IosCaptureFailure.NothingRecorded))
            }
            mutableState.value = MovieState.ENDED
        }
    }

    /** Waits until the first frame is in the file. Throws why where it never gets there. */
    suspend fun awaitStarted() = started.await()

    /**
     * Waits for the recording to end and its file to be in place, and returns it. Cancelling
     * the caller gives the recording up.
     *
     * @throws IosCaptureException where nothing usable was recorded.
     */
    suspend fun finished(): Media = try {
        job.await().getOrThrow()
    } catch (cancelled: CancellationException) {
        job.cancel()
        throw cancelled
    }

    /** Pauses. False where it isn't recording. */
    fun pause(): Boolean = locked {
        val timeline = timeline ?: return@locked false
        if (mutableState.value != MovieState.RECORDING || !timeline.pause(clock.nowNanos())) {
            return@locked false
        }
        mutableState.value = MovieState.PAUSED
        true
    }

    /** Resumes into the same file. False where it isn't paused. */
    fun resume(): Boolean = locked {
        val timeline = timeline ?: return@locked false
        if (mutableState.value != MovieState.PAUSED || !timeline.resume(clock.nowNanos())) {
            return@locked false
        }
        mutableState.value = MovieState.RECORDING
        flushAudio()
        true
    }

    /**
     * Asks the recording to end now. The file keeps what was captured until now, so it waits
     * for that to arrive, for at most [MovieRequest.drainTimeoutMillis]. Asking again does
     * nothing.
     */
    fun stop() {
        locked { stopAt(clock.nowNanos()) }
        scope.launch {
            withTimeoutOrNull(request.drainTimeoutMillis) { ending.await() }
            locked { end(null) }
        }
    }

    /**
     * Ends the recording at once with what's in the file, as when the system interrupts the
     * camera or the microphone, or the app leaves the screen: nothing more is coming.
     */
    fun interrupted() = locked {
        stopAt(clock.nowNanos())
        mutableProgress.value = mutableProgress.value.copy(interrupted = true)
        // Nothing more will come to decide the sound still waiting, so it's decided now.
        while (waiting.isNotEmpty()) waiting.removeFirst().use { take(it) }
        end(null)
    }

    /** Gives the recording up: it stops, and its file is deleted. */
    fun cancel() {
        job.cancel()
    }

    override fun video(buffer: MediaBuffer) = locked {
        if (!accepting) return@locked
        val timeline = timeline ?: return@locked
        if (timeline.isStopped && buffer.ptsNanos >= timeline.stoppedAt) {
            videoPastStop = true
            endIfDrained()
            return@locked
        }
        val fileNanos = timeline.video(buffer.ptsNanos) ?: return@locked
        val limit = request.maxDurationNanos
        if (limit != null && fileNanos + frameNanos > limit) {
            // This frame would run past the limit, so the recording ends where it was captured.
            mutableProgress.value = mutableProgress.value.copy(reachedLimit = true)
            stopAt(buffer.ptsNanos)
            videoPastStop = true
            endIfDrained()
            return@locked
        }
        val writer = writer ?: open(buffer) ?: return@locked
        val copy = buffer.copy(0, 1, fileNanos, SampleBuffer.NANOS, crop)
        val appended = copy != null && writer.appendVideo(copy)
        copy?.close()
        if (!appended) {
            writer.errorCode?.let {
                end(IosCaptureFailure.CameraFailed(it))
                return@locked
            }
        }
        val progress = mutableProgress.value
        mutableProgress.value = progress.copy(
            frames = progress.frames + if (appended) 1 else 0,
            droppedFrames = progress.droppedFrames + if (appended) 0 else 1,
            recordedNanos = timeline.recordedNanos(frameNanos),
        )
        if (fileNanos - bytesReadAt >= BYTES_EVERY_NANOS) {
            bytesReadAt = fileNanos
            checkSize(writer, buffer.ptsNanos)
        }
        flushAudio()
    }

    override fun audio(buffer: MediaBuffer) = locked {
        if (!accepting || request.audio == null || buffer.frames <= 0) return@locked
        if (writer == null && waiting.size >= MAX_WAITING_BUFFERS) waiting.removeFirst().close()
        waiting.addLast(buffer.retain())
        if (writer != null) flushAudio()
    }

    /** Records into the file at [path], once [io] has named it, until the recording ends. */
    private suspend fun record(path: String) {
        locked {
            this.path = path
            timeline = RecordingTimeline(clock.nowNanos(), request.slowdown, request.steadyRate)
            accepting = true
        }
        try {
            if (withTimeoutOrNull(request.firstFrameTimeoutMillis) { started.await() } == null) {
                // A first frame may have come as the time ran out, so it's checked under the lock.
                locked { if (writer == null) end(IosCaptureFailure.NothingRecorded) }
                started.await()
            }
            ending.await()?.let { throw IosCaptureException(it) }
            val finishing = background.begin("Finishing a recording")
            try {
                val writer = locked { writer }
                    ?: throw IosCaptureException(IosCaptureFailure.NothingRecorded)
                val code = suspendCancellableCoroutine { continuation ->
                    writer.finish { if (continuation.isActive) continuation.resume(it) }
                }
                if (code != null) throw IosCaptureException(IosCaptureFailure.CameraFailed(code))
            } finally {
                finishing.close()
            }
        } catch (t: Throwable) {
            locked {
                accepting = false
                writer?.cancel()
            }
            throw t
        }
    }

    /** Opens the file's writer for frames like [first], or ends the recording where it can't. */
    private fun open(first: MediaBuffer): MovieWriter? {
        val path = path ?: return null
        crop = request.crop?.let { pixelRect(it, first.width, first.height, even = true) }
        val cropped = crop?.width ?: first.width
        val croppedHeight = crop?.height ?: first.height
        // The encoder shrinks the frames to the quality's size, in even pixels as 4:2:0 needs.
        val shorter = minOf(cropped, croppedHeight)
        val lines = request.lines
        val scale = if (lines != null && shorter > lines) lines.toDouble() / shorter else 1.0
        val width = if (scale == 1.0) cropped else evenAtLeast2(cropped * scale)
        val height = if (scale == 1.0) croppedHeight else evenAtLeast2(croppedHeight * scale)
        val format = MovieFormat(
            width = width,
            height = height,
            codec = request.codec,
            bitRate = request.bitRate
                ?: defaultBitRate(width, height, request.frameRate, request.codec),
            frameRate = request.frameRate,
            audio = request.audio,
            location = request.metadata.location,
            realTime = request.realTime,
        )
        val writer = writers.create(path, format)?.takeIf { it.start() }
        if (writer == null) {
            end(IosCaptureFailure.Unsupported("${request.codec.label} video at ${width}x$height"))
            return null
        }
        this.writer = writer
        bitRate = format.bitRate + (request.audio?.bitRate ?: 0)
        mutableState.value = MovieState.RECORDING
        started.complete(Unit)
        return writer
    }

    /** Stops at [captureNanos], once: the file keeps what was captured before it. */
    private fun stopAt(captureNanos: Long) {
        val timeline = timeline
        if (timeline == null || writer == null) {
            // Nothing is in the file yet, so there's nothing to keep.
            end(IosCaptureFailure.NothingRecorded)
            return
        }
        if (!timeline.stop(captureNanos)) return
        mutableState.value = MovieState.STOPPING
        flushAudio()
        endIfDrained()
    }

    /** Ends the recording once both streams have passed the stop, so nothing before it is lost. */
    private fun endIfDrained() {
        if (videoPastStop && (request.audio == null || audioPastStop)) end(null)
    }

    /** Ends the recording: with [failure], or to finish its file where that's null. */
    private fun end(failure: IosCaptureFailure?) {
        if (ending.isCompleted) return
        accepting = false
        mutableState.value = MovieState.STOPPING
        ending.complete(failure)
        if (!started.isCompleted) {
            started.completeExceptionally(
                IosCaptureException(failure ?: IosCaptureFailure.NothingRecorded))
        }
    }

    /** Appends the waiting sound whose place is known, in order. */
    private fun flushAudio() {
        if (writer == null) return
        while (waiting.isNotEmpty() && isDecided(waiting.first())) {
            waiting.removeFirst().use { take(it) }
        }
    }

    /**
     * Whether it's known which of [buffer]'s samples are in the recording: those captured before
     * now are, unless paused, but a pause under way may yet end before its later ones.
     */
    private fun isDecided(buffer: MediaBuffer): Boolean {
        val timeline = timeline ?: return false
        return timeline.isStopped || !timeline.isPaused ||
            buffer.ptsNanos + durationOf(buffer) <= clock.nowNanos()
    }

    /** Appends the samples of [buffer] that are in the recording, each where it belongs. */
    private fun take(buffer: MediaBuffer) {
        val timeline = timeline ?: return
        val writer = writer ?: return
        if (timeline.isStopped && buffer.ptsNanos + durationOf(buffer) >= timeline.stoppedAt) {
            audioPastStop = true
        }
        for (piece in timeline.audio(buffer.ptsNanos, buffer.frames, buffer.sampleRate)) {
            val copy = buffer.copy(piece.first, piece.count, piece.fileFrame, buffer.sampleRate)
                ?: continue
            if (!writer.appendAudio(copy)) {
                writer.errorCode?.let { end(IosCaptureFailure.CameraFailed(it)) }
            }
            copy.close()
        }
        mutableProgress.value =
            mutableProgress.value.copy(recordedNanos = timeline.recordedNanos(frameNanos))
        endIfDrained()
    }

    /**
     * Reads the file's size, and ends the recording after the frame captured at [captureNanos]
     * where the next stretch could take it past its limit: AVAssetWriter writes in bursts, and
     * the index comes last.
     */
    private fun checkSize(writer: MovieWriter, captureNanos: Long) {
        val bytes = writer.bytesWritten
        mutableProgress.value = mutableProgress.value.copy(bytes = bytes)
        val limit = request.maxBytes ?: return
        val margin = bitRate.toLong() * SIZE_MARGIN_NANOS / NANOS_PER_SECOND / 8 + INDEX_BYTES
        if (bytes + margin >= limit) {
            mutableProgress.value = mutableProgress.value.copy(reachedLimit = true)
            stopAt(captureNanos + frameNanos)
            videoPastStop = true
            endIfDrained()
        }
    }

    /** How long [buffer] lasts. */
    private fun durationOf(buffer: MediaBuffer): Long =
        if (buffer.sampleRate > 0) buffer.frames * NANOS_PER_SECOND / buffer.sampleRate
        else buffer.durationNanos

    /** Runs [block] holding [lock]. */
    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    companion object {
        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000L

        /** How often, in file time, the file's size is read. */
        private const val BYTES_EVERY_NANOS = 250_000_000L

        /** How far ahead the size limit looks: AVAssetWriter writes about this much at a time. */
        private const val SIZE_MARGIN_NANOS = 1_000_000_000L

        /** Room kept under a size limit for the index AVAssetWriter writes last. */
        private const val INDEX_BYTES = 64 * 1024L

        /** Sound kept while the first frame is awaited: a few seconds' worth. */
        private const val MAX_WAITING_BUFFERS = 200

        /**
         * A bit rate that suits [width] x [height] frames at [frameRate] in [codec]: a tenth of
         * a bit a pixel a frame for H.264, which HEVC matches at about two thirds of it.
         */
        fun defaultBitRate(width: Int, height: Int, frameRate: Double, codec: VideoCodec): Int {
            val h264 = width.toDouble() * height * frameRate * 0.1
            return (if (codec == VideoCodec.HEVC) h264 * 0.65 else h264).roundToLong()
                .coerceIn(500_000, 50_000_000).toInt()
        }
    }
}

/** [size] rounded to an even number of pixels, and at least 2. */
private fun evenAtLeast2(size: Double): Int = maxOf(2, (size / 2).roundToInt() * 2)
