package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.BurstPicture
import com.xlythe.camera.compose.CameraCapture
import com.xlythe.camera.compose.CameraControl
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.CaptureFailure
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.CaptureLocation
import com.xlythe.camera.compose.CaptureQuality
import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.NoControls
import com.xlythe.camera.compose.extension
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.PictureExtras
import com.xlythe.camera.compose.PictureFormat
import com.xlythe.camera.compose.PictureOptions
import com.xlythe.camera.compose.PlatformRecording
import com.xlythe.camera.compose.RecordingOptions
import com.xlythe.camera.compose.SLOW_MOTION_PLAYBACK_RATE
import com.xlythe.camera.compose.VideoMode
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.CaptureGeometry
import com.xlythe.camera.compose.media.CaptureUnsupportedException
import com.xlythe.camera.compose.media.CropRect
import com.xlythe.camera.compose.media.EncoderCatalog
import com.xlythe.camera.compose.media.EncoderSupport
import com.xlythe.camera.compose.media.ExifMetadata
import com.xlythe.camera.compose.media.ExifWriter
import com.xlythe.camera.compose.media.FrameHub
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.MotionClips
import com.xlythe.camera.compose.media.Recording
import com.xlythe.camera.compose.media.RecordingRequest
import com.xlythe.camera.compose.media.StillCapture
import com.xlythe.camera.compose.media.StillEncoder
import com.xlythe.camera.compose.media.StillFormat
import com.xlythe.camera.compose.media.StillRequest
import com.xlythe.camera.compose.media.VideoRecorder
import com.xlythe.camera.compose.media.writeNew
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import kotlin.math.ceil
import kotlin.math.floor

/**
 * An open desktop camera's pictures and recordings, for the shared session: taken from the frames
 * its stream hands [hub] as it shows them, shaped as [preview] shows them, mirrored as it mirrors
 * them and cut to what its viewfinder shows. Pictures are JPEG and recordings MP4, with sound
 * from what [microphone] gives.
 */
internal class DesktopCameraCapture(
    /** The media runtime the camera streams on. */
    runtime: MediaRuntime,
    /** What the camera shows, which every capture keeps to. */
    private val preview: DesktopPreview,
    /** The microphone a recording with sound takes it from, or null where there's none. */
    private val microphone: () -> AudioInput?,
    /** Writes the files. */
    io: MediaIo = MediaIo(),
    /** What the machine can encode. */
    private val catalog: EncoderCatalog = EncoderCatalog(runtime),
) : CameraCapture, AutoCloseable {
    /** Where the stream hands each frame it shows, and captures take frames from. */
    val hub = FrameHub(runtime)

    /** Encodes the pictures. */
    private val encoder = StillEncoder(runtime, catalog)

    /** Takes the pictures. */
    private val stills = StillCapture(runtime, hub, encoder, io)

    /** Makes the recordings. */
    private val recorder = VideoRecorder(runtime, hub, io, catalog)

    /** Keeps the moments before each picture while motion photos are on, and records clips. */
    private val motion = MotionClips(runtime, hub, recorder)

    /**
     * The EXIF of the pictures written lately, by their paths, for a photo mode's processing to
     * carry over. Only the last few are kept, which is a mode's burst. Guarded by itself.
     */
    private val written = LinkedHashMap<String, ExifMetadata>()

    /** Reads and writes the pictures the session processes for a photo mode. */
    val processing = DesktopPictureProcessing { path -> synchronized(written) { written[path] } }

    /**
     * Where recordings run. They outlive the call that starts them and end themselves, closing
     * included, so nothing cancels it.
     */
    private val recordings = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The recording under way, which closing the camera stops. Guarded by this. */
    private var active: Recording? = null

    /** Whether a recording can take sound from a microphone. */
    val hasMicrophone: Boolean
        get() = microphone() != null

    override val videoType: MimeType = MimeType.MP4

    /**
     * Starts an exposure bracket's steps on the camera, or null where the desktop reaches none of
     * its controls, so brackets aren't implemented. Set once the camera's controls are known.
     */
    @Volatile
    var exposureSteps: (() -> ExposureSteps)? = null

    /**
     * The formats pictures are written in: JPEG and PNG, encoded from the camera's frame, where
     * the machine has their encoders. A webcam sends frames it has already processed, so there
     * are no sensor readings for a DNG, and no gain map for Ultra HDR; HEIF has no encoder here
     * yet.
     */
    fun pictureFormats(): Map<PictureFormat, Capability<Unit>> = mapOf(
        PictureFormat.JPEG to capabilityOf(catalog.still(StillFormat.JPEG)),
        PictureFormat.HEIF to capabilityOf(catalog.still(StillFormat.HEIC)),
        PictureFormat.PNG to capabilityOf(catalog.still(StillFormat.PNG)),
        PictureFormat.RAW to Capability.Unsupported,
        PictureFormat.ULTRA_HDR to Capability.Unsupported,
    )

    override suspend fun takePicture(
        path: String,
        options: PictureOptions,
        format: PictureFormat,
    ): MediaOrientation =
        captureFailures {
            val request = stillRequest(options, format)
            if (motion.isOn && request.format == StillFormat.JPEG) {
                return@captureFailures motionPhoto(path, request, options.quality)
            }
            val still = stills.captureTo(path, request).still
            remember(path, still.exif)
            still.orientation
        }

    /**
     * Makes each JPEG from now on a motion photo, with a clip of the moments either side of it,
     * or a still alone. Its clip is recorded as a recording is, so it's as supported as they are.
     */
    fun setMotionPhoto(enabled: Boolean) = motion.setEnabled(enabled)

    /**
     * Takes a motion photo as [request] asks into a new file at [path]: the picture, then its
     * clip of the moments either side of it, cut and mirrored as the picture is, at [quality]'s
     * lines and no more than [CLIP_LINES], written after it as Google's motion photos are. It's
     * written once the clip is done, about a second and a half after the picture's frame.
     */
    private suspend fun motionPhoto(path: String, request: StillRequest, quality: CaptureQuality): MediaOrientation {
        val taken = stills.take(request)
        val clip = File.createTempFile("motion-", ".mp4")
        try {
            val lines = minOf(linesOf(quality) ?: CLIP_LINES, CLIP_LINES)
            val presentationUs = motion.record(clip.path, taken.captureNanos, geometry(lines), recordings)
            val still = taken.still
            val bytes = PictureExtras.withClip(
                still.bytes, PictureExtras.read(still.bytes).xmp, clip.readBytes() to presentationUs)
            writeNew(path, bytes)
            remember(path, still.exif)
            return still.orientation
        } finally {
            clip.delete()
        }
    }

    override fun takeExposureBracket(
        directory: String,
        steps: List<Float>,
        options: PictureOptions,
        compensation: Float,
    ): Flow<BurstPicture> {
        val start = exposureSteps ?: throw CaptureException(CaptureFailure.NotImplemented)
        val request = stillRequest(options, PictureFormat.JPEG)
        return flow {
            val exposure = try {
                start()
            } catch (e: ControlException) {
                throw CaptureException(CaptureFailure.Unsupported, e)
            }
            try {
                for ((index, step) in steps.withIndex()) {
                    exposure.step(step)
                    // A webcam never says when its frames have the exposure; they follow it
                    // within this long.
                    delay(EXPOSURE_SETTLE_MILLIS)
                    val path = File(directory, "bracket-$index.jpg").path
                    val orientation = captureFailures {
                        val still = stills.captureTo(path, request).still
                        remember(path, still.exif)
                        still.orientation
                    }
                    emit(BurstPicture(path, orientation))
                }
            } finally {
                withContext(NonCancellable) { exposure.finish(compensation) }
            }
        }
    }

    override fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture> {
        var index = 0
        val request = stillRequest(options, format)
        return stills.burst(count, request)
            .map { taken ->
                val path = File(directory, "burst-${index++}.${request.format.mimeType.extension}").path
                writeNew(path, taken.still.bytes)
                remember(path, taken.still.exif)
                BurstPicture(path, taken.still.orientation)
            }
            .catch { throw shared(it) }
    }

    override suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording =
        startRecording(path, options, VideoMode())

    override suspend fun startRecording(
        path: String,
        options: RecordingOptions,
        mode: VideoMode,
    ): PlatformRecording {
        val slowMotion = mode.slowMotionFrameRate != null
        // A slowed recording has no sound, which would play as noise.
        val audio = if (options.audio && !slowMotion) {
            microphone() ?: throw CaptureException(CaptureFailure.Unsupported)
        } else {
            null
        }
        val request = RecordingRequest(
            geometry = geometry(options.quality),
            audio = audio,
            maxDurationNanos = options.maxDuration?.inWholeNanoseconds,
            maxBytes = options.maxBytes,
            location = placeOf(options.location),
            slowdown = mode.slowdown,
            frameRate = if (slowMotion) SLOW_MOTION_PLAYBACK_RATE else mode.frameRate,
        )
        val recording = captureFailures { recorder.record(path, request, recordings) }
        try {
            captureFailures { recording.awaitStarted() }
        } catch (t: Throwable) {
            recording.cancel()
            throw t
        }
        synchronized(this) { active = recording }
        return Started(recording)
    }

    /** A JPEG with the EXIF a picture's own has: when, its size, upright, and where. */
    override suspend fun writePanorama(picture: ArgbPicture, path: String, location: CaptureLocation) {
        val taken = Instant.now()
        captureFailures {
            val bytes = withContext(Dispatchers.Default) {
                val jpeg = DesktopPictureProcessing.jpegOf(picture, StillEncoder.DEFAULT_QUALITY)
                val exif = ExifMetadata(
                    orientation = MediaOrientation.NORMAL,
                    width = picture.width,
                    height = picture.height,
                    capturedAt = taken,
                    compressedYCbCr = true,
                    location = placeOf(location),
                )
                ExifWriter.intoJpeg(jpeg, ExifWriter.tiff(exif))
            }
            writeNew(path, bytes)
        }
    }

    /** Stops the recording under way, keeping what it recorded, and lets the frames go. */
    override fun close() {
        synchronized(this) { active }?.stop()
        motion.close()
        hub.clear()
        encoder.close()
    }

    /** Keeps the EXIF written into the picture at [path]. */
    private fun remember(path: String, exif: ExifMetadata) {
        synchronized(written) {
            written.remove(path)
            written[path] = exif
            // In the order written, so the first is the oldest.
            if (written.size > KEPT_EXIF) written.remove(written.keys.first())
        }
    }

    /**
     * A picture's request: the preview's shape, upright as it shows it, as [options] ask, in
     * [format], one [pictureFormats] supports.
     */
    private fun stillRequest(options: PictureOptions, format: PictureFormat): StillRequest =
        StillRequest(
            format = when (format) {
                PictureFormat.PNG -> StillFormat.PNG
                PictureFormat.HEIF -> StillFormat.HEIC
                else -> StillFormat.JPEG
            },
            geometry = geometry(options.quality),
            location = placeOf(options.location),
        )

    /**
     * Where a capture tagged as [location] says it was taken, or null to say nothing. The
     * desktop reads no location service, so the device's own location is never known.
     */
    private fun placeOf(location: CaptureLocation): GeoLocation? =
        (location as? CaptureLocation.Given)?.location

    /**
     * How the preview shows the frames, mirrored as it mirrors them and cut to what it shows, at
     * [quality]'s lines.
     */
    private fun geometry(quality: CaptureQuality): CaptureGeometry = geometry(linesOf(quality))

    /**
     * How the preview shows the frames, mirrored as it mirrors them and cut to what it shows, at
     * [lines] along the shorter side, or the camera's own where that's null.
     */
    private fun geometry(lines: Int?): CaptureGeometry {
        val shown = preview.geometry.value
        val crop = shown?.let { geometry ->
            preview.visibleFrame?.let { frame ->
                pixelCrop(frame.left, frame.top, frame.right, frame.bottom,
                    geometry.buffer.width, geometry.buffer.height)
            }
        }
        return CaptureGeometry(mirrored = shown?.mirrored ?: false, crop = crop, lines = lines)
    }

    /** What [support] means for a capability. */
    private fun capabilityOf(support: EncoderSupport): Capability<Unit> = when (support) {
        is EncoderSupport.Supported -> Capability.Supported(Unit)
        is EncoderSupport.Unsupported -> Capability.Unsupported
        EncoderSupport.NotImplemented -> Capability.NotImplemented
    }

    /** A recording the session drives. */
    private inner class Started(
        /** The recording. */
        private val recording: Recording,
    ) : PlatformRecording {
        override suspend fun pause() {
            if (!recording.pause() && !recording.progress.value.paused) {
                throw CaptureException(CaptureFailure.CameraClosed)
            }
        }

        override suspend fun resume() {
            recording.resume()
        }

        override fun stop() {
            recording.stop()
        }

        override suspend fun finished(): MediaOrientation {
            try {
                captureFailures { recording.await() }.media.close()
                return MediaOrientation.NORMAL
            } catch (e: CancellationException) {
                recording.cancel()
                throw e
            } finally {
                synchronized(this@DesktopCameraCapture) {
                    if (active === recording) active = null
                }
            }
        }
    }

    internal companion object {
        /** The lines [quality] keeps along a capture's shorter side, or null for the camera's. */
        fun linesOf(quality: CaptureQuality): Int? = when (quality) {
            CaptureQuality.LOW -> 480
            CaptureQuality.MEDIUM -> 720
            CaptureQuality.HIGH -> 1080
            CaptureQuality.MAX -> null
        }

        /**
         * The whole pixels of a [width] x [height] frame that the region from ([left], [top]) to
         * ([right], [bottom]), in frame coordinates, covers, or null for all of it or none.
         */
        fun pixelCrop(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            width: Int,
            height: Int,
        ): CropRect? {
            // A hair inside each edge first, so a float's rounding never grows it by a pixel.
            val x0 = floor(left.coerceIn(0f, 1f) * width.toDouble() + EDGE).toInt()
            val y0 = floor(top.coerceIn(0f, 1f) * height.toDouble() + EDGE).toInt()
            val x1 = ceil(right.coerceIn(0f, 1f) * width.toDouble() - EDGE).toInt().coerceAtMost(width)
            val y1 = ceil(bottom.coerceIn(0f, 1f) * height.toDouble() - EDGE).toInt()
                .coerceAtMost(height)
            if (x1 <= x0 || y1 <= y0) return null
            if (x0 == 0 && y0 == 0 && x1 == width && y1 == height) return null
            return CropRect(x0, y0, x1 - x0, y1 - y0)
        }

        /** The most lines a motion photo's clip keeps along its shorter side, as Android's do. */
        private const val CLIP_LINES = 1080

        /** How many pictures' EXIF is kept: a photo mode's longest burst, and some. */
        private const val KEPT_EXIF = 16

        /** How far inside a pixel's edge a crop's edge may fall and still be on it, in pixels. */
        private const val EDGE = 1e-3

        /** Runs [block], telling its failures as the shared session does. */
        private inline fun <T> captureFailures(block: () -> T): T = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw shared(e)
        }

        /** [e] as the shared session says it. */
        private fun shared(e: Throwable): Throwable = when (e) {
            is CancellationException, is CaptureException -> e
            is CaptureUnsupportedException -> CaptureException(CaptureFailure.Unsupported)
            is MediaException -> CaptureException(CaptureFailure.WriteFailed(e.failure))
            // The camera gave no frame: it has stopped streaming.
            is IllegalStateException -> CaptureException(CaptureFailure.CameraClosed)
            else -> CaptureException(CaptureFailure.SystemError(0))
        }
    }
}

/**
 * A desktop camera's controls: [camera]'s, which a V4L2 camera has and others don't, and its
 * motion photos, which [capture] takes.
 */
internal class DesktopCameraControl(
    /** The camera's own controls, or [NoControls] for a camera without. */
    private val camera: CameraControl,
    /** Its pictures and recordings. */
    private val capture: DesktopCameraCapture,
) : CameraControl by camera {
    override suspend fun setMotionPhoto(enabled: Boolean) = capture.setMotionPhoto(enabled)
}

/**
 * An exposure bracket's steps on a camera, from the exposure it metered as the bracket began.
 * Each call is the camera's, on the caller's thread.
 */
internal interface ExposureSteps {
    /** Sets the exposure [ev] stops from the metered one. */
    suspend fun step(ev: Float)

    /** Gives the exposure back to the camera, at the session's compensation of [compensation] EV. */
    suspend fun finish(compensation: Float)
}

/** How long a webcam's frames are given to follow a new exposure. */
private const val EXPOSURE_SETTLE_MILLIS = 1_000L
