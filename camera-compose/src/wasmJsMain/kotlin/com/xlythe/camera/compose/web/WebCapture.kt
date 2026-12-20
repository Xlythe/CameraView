package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.BurstPicture
import com.xlythe.camera.compose.CameraCapture
import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.CaptureFailure
import com.xlythe.camera.compose.CaptureLocation
import com.xlythe.camera.compose.CaptureQuality
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.ExifBlock
import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.Mp4Priming
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.PictureExtras
import com.xlythe.camera.compose.PictureFormat
import com.xlythe.camera.compose.PictureOptions
import com.xlythe.camera.compose.PlatformRecording
import com.xlythe.camera.compose.RecordingOptions
import com.xlythe.camera.compose.SLOW_MOTION_PLAYBACK_RATE
import com.xlythe.camera.compose.UnavailableReason
import com.xlythe.camera.compose.VideoMode
import com.xlythe.camera.compose.extension
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.platformFileSystem
import com.xlythe.camera.compose.platformTemporaryDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.IOException
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What a browser camera captures, from the frames its preview shows: each picture and recording
 * is cut to what the viewfinder shows and mirrored as it is, at the quality's lines, as the
 * desktop's are. Pictures are drawn on a canvas and encoded by it; recordings are a canvas drawn
 * with each frame, recorded by MediaRecorder as MP4 where the browser writes it and WebM where
 * it doesn't.
 */
internal class WebCapture(
    /** The video element showing the camera's stream. */
    private val video: VideoJs,
    /** The preview, for what the viewfinder shows and whether it mirrors. */
    private val preview: WebPreview,
    /** The camera's frame rate, or 0 where the browser doesn't say. */
    private val rate: Double,
    /** The camera's controls, which step an exposure bracket, or null where it has none. */
    private val control: WebCameraControl?,
    /** The session's effects, which pictures and recordings are drawn with, as the preview is. */
    private val effects: WebEffects? = null,
    /** What the browser's WebCodecs encode, or null where it has no video encoder. */
    private val encoding: WebEncodingSupport? = null,
) : CameraCapture {
    /** The container MediaRecorder writes here, or null where it writes none this can use. */
    private val recordable: String? = recordableType(RECORDABLE_TYPES).ifEmpty { null }

    /**
     * Whether recordings are encoded through WebCodecs and written as MP4s here, as every other
     * platform writes them: where the browser encodes both the picture and the sound.
     */
    val encodes: Boolean = encoding?.audio == true

    /** Whether the browser encodes video, for steady rates, slow motion and motion photos' clips. */
    val encodesVideo: Boolean = encoding != null

    /** The type of the files recordings are, or null where this browser doesn't record. */
    val recordedType: MimeType? = if (encodes) MimeType.MP4 else recordable?.let { MimeType(it.substringBefore(';')) }

    /** The clips motion photos keep while they're on, or null while they're off. */
    private var motion: MotionClips? = null

    override val videoType: MimeType
        get() = recordedType ?: MimeType.MP4

    /** The recording under way, if any. */
    private var active: WebRecording? = null

    /** Whether the camera has closed, after which nothing captures. */
    private var closed = false

    override suspend fun takePicture(path: String, options: PictureOptions, format: PictureFormat): MediaOrientation {
        val type = when (format) {
            PictureFormat.JPEG -> MimeType.JPEG
            PictureFormat.PNG -> MimeType.PNG
            else -> throw CaptureException(CaptureFailure.Unsupported)
        }
        if (closed) throw CaptureException(CaptureFailure.CameraClosed)
        val cut = cut(options.quality)
        val clips = motion.takeIf { format == PictureFormat.JPEG }
        // When the frame is drawn, not when its JPEG is done, which takes a while.
        val stillUs = clips?.now()
        val grabbed = grabFrame(
            source(), cut.x, cut.y, cut.width, cut.height, cut.outWidth, cut.outHeight,
            preview.mirrored, type.value, JPEG_QUALITY,
        ).await<BytesJs?>()?.toByteArray()
            ?: throw CaptureException(if (closed) CaptureFailure.CameraClosed else CaptureFailure.SystemError(0))
        // A canvas writes no EXIF, so the place, where there is one, is the picture's only tag.
        val place = placeOf(options.location)
        val tagged = if (place == null) grabbed else ExifBlock.withExif(grabbed, ExifBlock.empty().located(place))
        // A motion photo's clip follows its picture, as Google's motion photos keep it.
        val bytes = if (clips == null || stillUs == null) tagged else PictureExtras.withClip(tagged, null, clips.clipAround(stillUs))
        writing { platformFileSystem.write(path.toPath()) { write(bytes) } }
        return MediaOrientation.NORMAL
    }

    /**
     * Makes each JPEG from now on a motion photo, with a clip of the moments either side of it,
     * or with false a still alone. The clip's frames are encoded as they come while it's on.
     */
    fun setMotionPhoto(enabled: Boolean) {
        if (!enabled) {
            motion?.close()
            motion = null
            return
        }
        if (motion != null) return
        val support = encoding ?: throw ControlException(ControlFailure.Unsupported)
        motion = MotionClips(support, cutAt(CLIP_LINES))
    }

    // Each picture is the next frame the stream shows, as fast as the canvas encodes them.
    override fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture> = flow {
        for (index in 0 until count) {
            val path = "$directory/burst-$index.${format.mimeType.extension}"
            emit(BurstPicture(path, takePicture(path, options, format)))
        }
    }

    override fun takeExposureBracket(
        directory: String,
        steps: List<Float>,
        options: PictureOptions,
        compensation: Float,
    ): Flow<BurstPicture> = flow {
        val control = control ?: throw CaptureException(CaptureFailure.Unsupported)
        try {
            for ((index, step) in steps.withIndex()) {
                try {
                    control.setExposureCompensation(step)
                } catch (e: ControlException) {
                    throw CaptureException(CaptureFailure.Unsupported, e)
                }
                // A browser never says when its frames have the exposure; they follow it within
                // this long.
                delay(EXPOSURE_SETTLE_MILLIS)
                val path = "$directory/bracket-$index.jpg"
                emit(BurstPicture(path, takePicture(path, options, PictureFormat.JPEG)))
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { if (!closed) control.setExposureCompensation(compensation) }
            }
        }
    }

    override suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording =
        startRecording(path, options, VideoMode())

    override suspend fun startRecording(path: String, options: RecordingOptions, mode: VideoMode): PlatformRecording {
        if (closed) throw CaptureException(CaptureFailure.CameraClosed)
        if (active != null) throw CaptureException(CaptureFailure.Busy)
        val slowMotion = mode.slowMotionFrameRate != null
        // Slow motion has no sound, as on every other platform.
        val withSound = options.audio && !slowMotion
        val support = encoding?.takeIf { encodes || !withSound }
        // Without WebCodecs, MediaRecorder records at the camera's rate alone.
        if (support == null && (mode.frameRate != null || slowMotion)) throw CaptureException(CaptureFailure.Unsupported)
        if (support == null && recordable == null) throw CaptureException(CaptureFailure.Unsupported)
        val audio = if (withSound) microphone() else null
        try {
            val recording = if (support != null) {
                startEncoded(path, options, mode, support, audio)
            } else {
                startRecorded(path, options, checkNotNull(recordable), audio)
            }
            active = recording
            return recording
        } catch (e: Throwable) {
            audio?.let(::stopStream)
            throw e
        }
    }

    /** The microphone's stream, for a recording with sound. */
    private suspend fun microphone(): MediaStreamJs {
        val answer = userMedia(false, "", 0, 0, 0.0).await<UserMediaJs>()
        return answer.stream ?: throw CaptureException(
            if (answer.error == "NotAllowedError") {
                CaptureFailure.Unavailable(
                    UnavailableReason.PermissionRequired(Permission.MICROPHONE, PermissionStatus.DENIED))
            } else {
                CaptureFailure.SystemError(0)
            })
    }

    /**
     * Starts a recording encoded through WebCodecs into an MP4 at [path], as [mode] says: at the
     * camera's own rate, at a steady one, or in slow motion, played back at
     * [SLOW_MOTION_PLAYBACK_RATE] frames a second.
     */
    private suspend fun startEncoded(
        path: String,
        options: RecordingOptions,
        mode: VideoMode,
        support: WebEncodingSupport,
        audio: MediaStreamJs?,
    ): WebRecording {
        val cut = cut(options.quality)
        val slowRate = mode.slowMotionFrameRate ?: 0
        val playedRate = when {
            slowRate > 0 -> SLOW_MOTION_PLAYBACK_RATE.toDouble()
            else -> mode.frameRate?.toDouble() ?: rate
        }
        val codec = encodableVideo(cut.outWidth, cut.outHeight, if (slowRate > 0) slowRate.toDouble() else playedRate, false)
        if (codec.isEmpty()) throw CaptureException(CaptureFailure.Unsupported)
        val place = placeOf(options.location)
        val channels = if (audio == null) 0 else support.channels
        val writer = writing { Mp4Writer(path, place) }
        val recording = WebRecording(path, audio, options)
        val audioCodec = if (audio == null) "" else support.audioCodec
        // AAC's encoders write priming before the sound, which players skip where the file says.
        val priming = if (audio == null) 0L else soundPriming(audioCodec, SOUND_RATE, channels)
        val sink = EncodedSink(
            writer, codec, audioCodec, failed = { recording.failed(CaptureFailure.WriteFailed(MediaFailure.IoError)) },
        ) { written ->
            val max = options.maxBytes
            if (max != null && written >= max) recording.stop()
        }
        val encoder = newEncoder(
            codec, cut.outWidth, cut.outHeight, playedRate, bitsPerSecond(cut.outWidth, cut.outHeight),
            audioCodec, SOUND_RATE, channels,
            sample = sink::sample,
            config = sink::config,
            failed = { recording.failed(CaptureFailure.SystemError(0)) },
        )
        val pump = pumpInto(
            encoder, video, cut.x, cut.y, cut.width, cut.height, cut.outWidth, cut.outHeight, preview.mirrored,
            mode.frameRate ?: 0, slowRate, KEY_EVERY_MILLIS, audio, SOUND_RATE, channels,
            draw = { source -> effects?.drawnFrom(source) },
        )
        val backend = EncodedBackend(encoder, pump, sink, recording, path, priming)
        try {
            // The recording starts once its sound has, as a camera's recorder does.
            soundStarted(pump, SOUND_START_MILLIS).await<JsBoolean>()
        } catch (e: CancellationException) {
            backend.cancel()
            throw e
        }
        recording.backend = backend
        return recording
    }

    /** Starts a recording through MediaRecorder, in [recordable], the container it writes, at the camera's rate. */
    private fun startRecorded(path: String, options: RecordingOptions, recordable: String, audio: MediaStreamJs?): WebRecording {
        // Firefox's recorder neither records nor stops when its type names a sound codec and the
        // stream has no sound, so a silent recording names the video codec alone.
        val type = if (audio != null) {
            recordable
        } else {
            recordableType(silentTypes(recordable)).ifEmpty { recordable }
        }
        val cut = cut(options.quality)
        val recording = WebRecording(path, audio, options)
        // The file starts empty, and each part MediaRecorder hands over is added to its end.
        writing { platformFileSystem.write(path.toPath()) {} }
        recording.backend = RecorderBackend(
            startRecorder(
                video, cut.x, cut.y, cut.width, cut.height, cut.outWidth, cut.outHeight, preview.mirrored,
                rate, audio, type, bitsPerSecond(cut.outWidth, cut.outHeight),
                effects = { effects?.drawn() },
                data = recording::append,
                stopped = recording::stopped,
                failed = { recording.failed(CaptureFailure.SystemError(0)) },
            ),
        )
        return recording
    }

    /**
     * What a motion photo's clips are made from while motion photos are on: the camera's frames,
     * cut as [cut] says, encoded as they come, with the last few seconds of them kept, so a
     * picture's clip holds the moments before it as well as after.
     */
    private inner class MotionClips(support: WebEncodingSupport, private val cut: Cut) {
        /** The encoded frames kept, oldest first. */
        private val kept = ArrayDeque<KeptSample>()

        /** The codec, decoder configuration and size of the frames, once the first is encoded. */
        private var entry: Mp4Writer.SampleEntry.Video? = null

        /** When the clip being made starts, which keeps its frames from being let go. */
        private var pinnedUs: Long? = null

        /** Told each time a frame is kept. */
        private val arrived = MutableStateFlow(0L)

        /** The encoders, made once the codec is known. */
        private var encoder: EncoderJs? = null

        /** What feeds them the camera's frames. */
        private var pump: PumpJs? = null

        /** Whether motion photos have been turned off. */
        private var closed = false

        init {
            CoroutineScope(Dispatchers.Default).launch {
                val codec = encodableVideo(cut.outWidth, cut.outHeight, rate, false)
                if (closed || codec.isEmpty()) return@launch
                val made = newEncoder(
                    codec, cut.outWidth, cut.outHeight, rate, bitsPerSecond(cut.outWidth, cut.outHeight),
                    "", 0, 0,
                    sample = { _, bytes, timestamp, _, key -> keep(bytes.toByteArray(), timestamp.toLong(), key) },
                    config = { _, description, width, height ->
                        description?.let {
                            entry = Mp4Writer.SampleEntry.Video("avc1", "avcC", it.toByteArray(), width, height)
                        }
                    },
                    failed = {},
                )
                encoder = made
                pump = pumpInto(
                    made, video, cut.x, cut.y, cut.width, cut.height, cut.outWidth, cut.outHeight, preview.mirrored,
                    0, 0, CLIP_KEY_EVERY_MILLIS, null, 0, 0,
                    draw = { source -> effects?.drawnFrom(source) },
                )
            }
        }

        /** When it is now on the clips' clock, in microseconds, or null before they've started. */
        fun now(): Long? = pump?.let { (pumpTime(it) * 1000).toLong() }

        /** Keeps an encoded frame, and lets go of those too old for any clip. */
        private fun keep(bytes: ByteArray, timestampUs: Long, key: Boolean) {
            kept.addLast(KeptSample(bytes, timestampUs, key))
            val oldest = minOf(timestampUs - KEPT_US, pinnedUs ?: Long.MAX_VALUE)
            // Let go up to the last key frame that's old enough, so the clip can start at one.
            val from = kept.indexOfLast { it.key && it.timestampUs <= oldest }
            repeat(maxOf(0, from)) { kept.removeFirst() }
            arrived.value = timestampUs
        }

        /**
         * The clip of the picture taken at [stillUs] on the clips' clock: from the last key frame
         * before [PRE_ROLL_US] ahead of it to [POST_ROLL_US] after, as an MP4, and when in it
         * the picture was taken, in microseconds.
         */
        suspend fun clipAround(stillUs: Long): Pair<ByteArray, Long> {
            pinnedUs = stillUs - PRE_ROLL_US
            try {
                // A slow machine's encoder runs behind the camera, so the clip waits on while
                // frames keep coming.
                var latest = arrived.value
                while (latest < stillUs + POST_ROLL_US) {
                    latest = withTimeoutOrNull(CLIP_WAIT_MILLIS) { arrived.first { it > latest } } ?: break
                }
                val entry = entry ?: throw CaptureException(CaptureFailure.SystemError(0))
                val startIndex = kept.indexOfLast { it.key && it.timestampUs <= stillUs - PRE_ROLL_US }
                    .takeIf { it >= 0 } ?: kept.indexOfFirst { it.key }
                if (startIndex < 0) throw CaptureException(CaptureFailure.SystemError(0))
                val samples = kept.drop(startIndex).takeWhile { it.timestampUs <= stillUs + POST_ROLL_US }
                val startUs = samples.first().timestampUs
                val path = "${platformTemporaryDirectory}/motion-${stillUs}.mp4"
                val writer = writing { Mp4Writer(path, null) }
                try {
                    val track = writer.add(entry)
                    for (sample in samples) writer.write(track, sample.bytes, sample.timestampUs - startUs, 0, sample.key)
                    writer.finish()
                    val bytes = platformFileSystem.read(path.toPath()) { readByteArray() }
                    return bytes to (stillUs - startUs).coerceAtLeast(0)
                } finally {
                    writer.abandon()
                    platformFileSystem.delete(path.toPath())
                }
            } finally {
                pinnedUs = null
            }
        }

        /** Stops encoding and lets the frames go. */
        fun close() {
            closed = true
            pump?.let(::stopPump)
            encoder?.let(::abandonEncoder)
            kept.clear()
        }
    }

    /** An encoded frame a motion photo's clip may hold. */
    private class KeptSample(
        /** Its bytes. */
        val bytes: ByteArray,
        /** When it shows on the clips' clock, in microseconds. */
        val timestampUs: Long,
        /** Whether a decoder may start at it. */
        val key: Boolean,
    )

    /** A JPEG through Skia, tagged as the camera's pictures are: with the place, where there's one. */
    override suspend fun writePanorama(picture: ArgbPicture, path: String, location: CaptureLocation) {
        val jpeg = WebPictureProcessing.jpegOf(picture)
        val place = placeOf(location)
        val bytes = if (place == null) jpeg else ExifBlock.withExif(jpeg, ExifBlock.empty().located(place))
        writing { platformFileSystem.write(path.toPath()) { write(bytes) } }
    }

    /** What a picture is drawn from now: the effects' canvas, drawn with this frame, or the video. */
    private fun source(): JsAny = effects?.drawn() ?: video

    /** Ends any recording, keeping what it recorded, as closing the camera does. */
    fun close() {
        closed = true
        active?.stop()
        motion?.close()
        motion = null
    }

    /**
     * What the viewfinder shows of the frame, in whole buffer pixels, and the size it's drawn
     * at: no more than [quality]'s lines along its shorter side.
     */
    private fun cut(quality: CaptureQuality): Cut = cutAt(linesOf(quality))

    /** What the viewfinder shows of the frame, drawn at no more than [lines] along its shorter side. */
    private fun cutAt(lines: Int?): Cut {
        val width = videoWidth(video)
        val height = videoHeight(video)
        val frame = preview.visibleFrame
        val left = ((frame?.left ?: 0f) * width).roundToInt().coerceIn(0, width - 1)
        val top = ((frame?.top ?: 0f) * height).roundToInt().coerceIn(0, height - 1)
        val right = ((frame?.right ?: 1f) * width).roundToInt().coerceIn(left + 1, width)
        val bottom = ((frame?.bottom ?: 1f) * height).roundToInt().coerceIn(top + 1, height)
        val cutWidth = right - left
        val cutHeight = bottom - top
        val scale = if (lines == null) 1.0 else minOf(1.0, lines.toDouble() / minOf(cutWidth, cutHeight))
        // Even sizes, which every video encoder takes.
        val outWidth = maxOf(2, (cutWidth * scale).roundToInt() / 2 * 2)
        val outHeight = maxOf(2, (cutHeight * scale).roundToInt() / 2 * 2)
        return Cut(left, top, cutWidth, cutHeight, outWidth, outHeight)
    }

    /** Runs a write to the page's files, failing as a capture does where it can't. */
    private inline fun <T> writing(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
    }

    /** A recording under way. */
    private inner class WebRecording(
        /** The file it's written to. */
        private val path: String,
        /** The microphone's stream, where it records sound. */
        private val audio: MediaStreamJs?,
        /** What the app asked for. */
        private val options: RecordingOptions,
    ) : PlatformRecording {
        /** What records it: MediaRecorder, or WebCodecs' encoders. */
        var backend: RecordingBackend? = null

        /** Completed once the last of the file is written, or with why it couldn't be. */
        private val done = CompletableDeferred<Unit>()

        /** How long it has recorded, not counting pauses, up to the last pause. */
        private var recorded = Duration.ZERO

        /** When it last started or resumed, or null while paused. */
        private var resumedAt: TimeMark? = TimeSource.Monotonic.markNow()

        /** The bytes written so far. */
        private var written = 0L

        /** Ends it at the app's limit on its length. */
        private val limit: Job? = options.maxDuration?.let { max ->
            CoroutineScope(Dispatchers.Default).launch {
                while (true) {
                    val left = max - elapsed()
                    if (left <= Duration.ZERO) break
                    delay(left)
                }
                stop()
            }
        }

        override suspend fun pause() {
            val running = backend ?: throw CaptureException(CaptureFailure.CameraClosed)
            if (running.stopped) throw CaptureException(CaptureFailure.CameraClosed)
            resumedAt?.let { recorded += it.elapsedNow() }
            resumedAt = null
            running.pause(true)
        }

        override suspend fun resume() {
            val running = backend ?: throw CaptureException(CaptureFailure.CameraClosed)
            if (running.stopped) return
            if (resumedAt == null) resumedAt = TimeSource.Monotonic.markNow()
            running.pause(false)
        }

        override fun stop() {
            backend?.stop()
        }

        override suspend fun finished(): MediaOrientation {
            try {
                done.await()
                return MediaOrientation.NORMAL
            } catch (e: CancellationException) {
                // Cancelled: the recorder stops, and the caller deletes the file.
                backend?.cancel()
                throw e
            } finally {
                limit?.cancel()
                audio?.let(::stopStream)
                if (active === this) active = null
            }
        }

        /** Adds a part of the file to its end. */
        fun append(bytes: BytesJs) {
            if (done.isCompleted) return
            val array = bytes.toByteArray()
            try {
                platformFileSystem.appendingSink(path.toPath()).buffer().use { it.write(array) }
            } catch (e: IOException) {
                failed(CaptureFailure.WriteFailed(MediaFailure.IoError))
                return
            }
            written += array.size
            // MediaRecorder writes in parts a quarter second long, so a recording stops at the
            // part that reaches the app's limit on its size.
            val max = options.maxBytes
            if (max != null && written + array.size >= max) stop()
        }

        /** Says the last of the file is written. */
        fun stopped() {
            done.complete(Unit)
        }

        /** Says the recording failed for [failure]. */
        fun failed(failure: CaptureFailure) {
            stop()
            done.completeExceptionally(CaptureException(failure))
        }

        /** How long it has recorded, not counting pauses. */
        private fun elapsed(): Duration = recorded + (resumedAt?.elapsedNow() ?: Duration.ZERO)
    }

    /** What records a recording: MediaRecorder or WebCodecs. */
    private interface RecordingBackend {
        /** Whether it has stopped, or is stopping. */
        val stopped: Boolean

        /** Pauses it, or resumes it where [paused] is false. */
        fun pause(paused: Boolean)

        /** Stops it, keeping what it recorded. */
        fun stop()

        /** Stops it, giving up what it recorded. */
        fun cancel() = stop()
    }

    /** A recording MediaRecorder records. */
    private class RecorderBackend(
        /** The browser's recorder. */
        private val recorder: RecorderJs,
    ) : RecordingBackend {
        override val stopped: Boolean
            get() = recorderStopped(recorder)

        override fun pause(paused: Boolean) = pauseRecorder(recorder, paused)

        override fun stop() = stopRecorder(recorder)
    }

    /** A recording WebCodecs encodes, into an MP4 [sink] writes. */
    private class EncodedBackend(
        /** The encoders. */
        private val encoder: EncoderJs,
        /** What feeds them. */
        private val pump: PumpJs,
        /** What writes their samples. */
        private val sink: EncodedSink,
        /** The recording, told once the file is written or has failed. */
        private val recording: WebRecording,
        /** Its file. */
        private val path: String,
        /** The samples the sound encoder writes before the sound, which the file says to skip. */
        private val priming: Long,
    ) : RecordingBackend {
        /** Whether it's stopping or stopped. */
        private var stopping = false

        override val stopped: Boolean
            get() = stopping

        override fun pause(paused: Boolean) = pausePump(pump, paused)

        override fun stop() {
            if (stopping) return
            stopping = true
            stopPump(pump)
            CoroutineScope(Dispatchers.Default).launch {
                // The encoders hand over what they hold before the movie box is written.
                if (finishEncoder(encoder).await<JsBoolean>().toBoolean() && sink.finish() && marked()) {
                    recording.stopped()
                } else {
                    sink.abandon()
                    recording.failed(CaptureFailure.SystemError(0))
                }
            }
        }

        /** Says in the file how much of the sound is the encoder's priming; false where it can't. */
        private fun marked(): Boolean {
            if (priming <= 0) return true
            return try {
                Mp4Priming.mark(path, priming)
                true
            } catch (e: IOException) {
                false
            }
        }

        override fun cancel() {
            if (stopping) return
            stopping = true
            stopPump(pump)
            abandonEncoder(encoder)
            sink.abandon()
        }
    }

    /** What a capture takes of each frame, and its size once drawn. */
    private class Cut(
        /** Its left edge in buffer pixels. */
        val x: Int,
        /** Its top edge in buffer pixels. */
        val y: Int,
        /** Its width in buffer pixels. */
        val width: Int,
        /** Its height in buffer pixels. */
        val height: Int,
        /** Its width once drawn. */
        val outWidth: Int,
        /** Its height once drawn. */
        val outHeight: Int,
    )

    private companion object {
        /**
         * The containers recordings are written in, best first: MP4 with H.264 and AAC, as on
         * every other platform, where the browser writes it, then WebM.
         */
        const val RECORDABLE_TYPES = "video/mp4;codecs=avc1.42E01E,mp4a.40.2|video/mp4;codecs=avc1,mp4a|" +
            "video/mp4|video/webm;codecs=vp9,opus|video/webm;codecs=vp8,opus|video/webm"

        /** [type]'s container with its video codec alone, then the container alone. */
        fun silentTypes(type: String): String {
            val container = type.substringBefore(';')
            val video = type.substringAfter("codecs=", "").substringBefore(',')
            return if (video.isEmpty()) container else "$container;codecs=$video|$container"
        }

        /** A JPEG's quality, from 0 to 1. */
        const val JPEG_QUALITY = 0.92

        /** The rate sound is recorded at, as every other platform records it. */
        const val SOUND_RATE = 48_000

        /**
         * How long a recording waits for its sound to start before it starts without it, the
         * sound joining when it comes.
         */
        const val SOUND_START_MILLIS = 5_000

        /** How often a recording has a key frame, where a player can start. */
        const val KEY_EVERY_MILLIS = 2_000.0

        /** How often a motion photo's clip has one, so a clip starts near where it should. */
        const val CLIP_KEY_EVERY_MILLIS = 500.0

        /** The most lines a motion photo's clip keeps along its shorter side, as Android's do. */
        const val CLIP_LINES = 1080

        /** How much of the moments before a motion photo's picture its clip holds. */
        const val PRE_ROLL_US = 1_500_000L

        /** How much of the moments after it. */
        const val POST_ROLL_US = 1_500_000L

        /** How long the clips' frames are kept, a key frame's worth past what a clip needs. */
        const val KEPT_US = PRE_ROLL_US + 1_000_000L

        /** How long a picture waits for its clip's next frame before the clip is made of those it has. */
        const val CLIP_WAIT_MILLIS = 2_000L


        /** How long a camera's frames take to follow a new exposure compensation. */
        const val EXPOSURE_SETTLE_MILLIS = 1_000L

        /**
         * Where [location] says a capture was taken: the device's position only where the page
         * may already read it, as the library never asks.
         */
        suspend fun placeOf(location: CaptureLocation): GeoLocation? = when (location) {
            is CaptureLocation.Given -> location.location
            CaptureLocation.None -> null
            CaptureLocation.Device -> grantedPosition().await<PositionJs?>()?.let { position ->
                fun Double.known() = takeUnless { it.isNaN() }
                runCatching {
                    GeoLocation(
                        latitude = position.latitude,
                        longitude = position.longitude,
                        altitude = position.altitude.known(),
                        accuracy = position.accuracy.known()?.toFloat(),
                        speed = position.speed.known()?.toFloat(),
                        bearing = position.heading.known()?.toFloat()?.takeIf { it >= 0f && it < 360f },
                        time = position.time.known()?.toLong(),
                    )
                }.getOrNull()
            }
        }

        /** The lines along the shorter side of each quality's captures, as the desktop's. */
        fun linesOf(quality: CaptureQuality): Int? = when (quality) {
            CaptureQuality.LOW -> 480
            CaptureQuality.MEDIUM -> 720
            CaptureQuality.HIGH -> 1080
            CaptureQuality.MAX -> null
        }

        /** A recording's bit rate for its size: about 0.1 bits a pixel at 30 frames a second. */
        fun bitsPerSecond(width: Int, height: Int): Int =
            (width.toLong() * height * 3).coerceIn(1_000_000L, 40_000_000L).toInt()
    }
}
