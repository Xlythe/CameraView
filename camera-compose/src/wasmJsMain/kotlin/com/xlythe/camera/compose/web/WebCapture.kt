package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.BurstPicture
import com.xlythe.camera.compose.CameraCapture
import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.CaptureFailure
import com.xlythe.camera.compose.CaptureLocation
import com.xlythe.camera.compose.CaptureQuality
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ExifBlock
import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.PictureFormat
import com.xlythe.camera.compose.PictureOptions
import com.xlythe.camera.compose.PlatformRecording
import com.xlythe.camera.compose.RecordingOptions
import com.xlythe.camera.compose.UnavailableReason
import com.xlythe.camera.compose.extension
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.platformFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
) : CameraCapture {
    /** The container MediaRecorder writes here, or null where it writes none this can use. */
    private val recordable: String? = recordableType(RECORDABLE_TYPES).ifEmpty { null }

    /** The type of the files recordings are, or null where this browser doesn't record. */
    val recordedType: MimeType? = recordable?.let { MimeType(it.substringBefore(';')) }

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
        val grabbed = grabFrame(
            source(), cut.x, cut.y, cut.width, cut.height, cut.outWidth, cut.outHeight,
            preview.mirrored, type.value, JPEG_QUALITY,
        ).await<BytesJs?>()?.toByteArray()
            ?: throw CaptureException(if (closed) CaptureFailure.CameraClosed else CaptureFailure.SystemError(0))
        // A canvas writes no EXIF, so the place, where there is one, is the picture's only tag.
        val place = placeOf(options.location)
        val bytes = if (place == null) grabbed else ExifBlock.withExif(grabbed, ExifBlock.empty().located(place))
        writing { platformFileSystem.write(path.toPath()) { write(bytes) } }
        return MediaOrientation.NORMAL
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

    override suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording {
        val recordable = recordable ?: throw CaptureException(CaptureFailure.Unsupported)
        if (closed) throw CaptureException(CaptureFailure.CameraClosed)
        if (active != null) throw CaptureException(CaptureFailure.Busy)
        val audio = if (options.audio) {
            val answer = userMedia(false, "", 0, 0, 0.0).await<UserMediaJs>()
            answer.stream ?: throw CaptureException(
                if (answer.error == "NotAllowedError") {
                    CaptureFailure.Unavailable(
                        UnavailableReason.PermissionRequired(Permission.MICROPHONE, PermissionStatus.DENIED))
                } else {
                    CaptureFailure.SystemError(0)
                })
        } else {
            null
        }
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
        recording.recorder = startRecorder(
            video, cut.x, cut.y, cut.width, cut.height, cut.outWidth, cut.outHeight, preview.mirrored,
            rate, audio, type, bitsPerSecond(cut.outWidth, cut.outHeight),
            effects = { effects?.drawn() },
            data = recording::append,
            stopped = recording::stopped,
            failed = { recording.failed(CaptureFailure.SystemError(0)) },
        )
        active = recording
        return recording
    }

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
    }

    /**
     * What the viewfinder shows of the frame, in whole buffer pixels, and the size it's drawn
     * at: no more than [quality]'s lines along its shorter side.
     */
    private fun cut(quality: CaptureQuality): Cut {
        val width = videoWidth(video)
        val height = videoHeight(video)
        val frame = preview.visibleFrame
        val left = ((frame?.left ?: 0f) * width).roundToInt().coerceIn(0, width - 1)
        val top = ((frame?.top ?: 0f) * height).roundToInt().coerceIn(0, height - 1)
        val right = ((frame?.right ?: 1f) * width).roundToInt().coerceIn(left + 1, width)
        val bottom = ((frame?.bottom ?: 1f) * height).roundToInt().coerceIn(top + 1, height)
        val cutWidth = right - left
        val cutHeight = bottom - top
        val lines = linesOf(quality)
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
        /** The browser's recorder. */
        var recorder: RecorderJs? = null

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
            val running = recorder ?: throw CaptureException(CaptureFailure.CameraClosed)
            if (recorderStopped(running)) throw CaptureException(CaptureFailure.CameraClosed)
            resumedAt?.let { recorded += it.elapsedNow() }
            resumedAt = null
            pauseRecorder(running, true)
        }

        override suspend fun resume() {
            val running = recorder ?: throw CaptureException(CaptureFailure.CameraClosed)
            if (recorderStopped(running)) return
            if (resumedAt == null) resumedAt = TimeSource.Monotonic.markNow()
            pauseRecorder(running, false)
        }

        override fun stop() {
            recorder?.let(::stopRecorder)
        }

        override suspend fun finished(): MediaOrientation {
            try {
                done.await()
                return MediaOrientation.NORMAL
            } catch (e: CancellationException) {
                // Cancelled: the recorder stops, and the caller deletes the file.
                stop()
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
