@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.photo.ArgbPicture
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVErrorDeviceAlreadyUsedByAnotherSession
import platform.AVFoundation.AVErrorDeviceInUseByAnotherApplication
import platform.AVFoundation.AVErrorDeviceNotConnected
import platform.AVFoundation.AVErrorDeviceWasDisconnected
import platform.AVFoundation.AVErrorSessionNotRunning
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSLock
import platform.Foundation.NSNumber
import kotlin.concurrent.Volatile

/**
 * What a recording takes from the capture session: the camera's frames and, where it was added
 * with sound, the microphone's. [AvfRecordingOutputs] is AVFoundation's data outputs; the tests
 * stand synthetic buffers in their place. Closing takes them out of the session.
 */
internal interface RecordingOutputs : AutoCloseable {
    /** The microphone's sound as AAC is to record it, or null without a microphone. */
    val audioFormat: AudioTrackFormat?

    /**
     * Turns and mirrors the frames as the preview shows them, for the length of a recording, so
     * its file plays upright with no orientation of its own.
     */
    fun lock(orientation: CaptureOrientation)

    /** Sends buffers to [sink] from now, or nowhere where it's null. */
    fun send(sink: SampleSink?)
}

/** How the viewfinder shows the camera now, which every capture keeps to. */
internal class CaptureView(
    /** How the preview turns and mirrors the frames. */
    val orientation: CaptureOrientation,
    /**
     * The part of the frame it shows, in frame coordinates as the sensor reads it, or null for
     * all of it.
     */
    val visibleFrame: Rect?,
    /** Degrees the shared geometry turns the frames upright, before it mirrors them. */
    val rotationDegrees: Int,
    /** Whether the shared geometry mirrors the frames. */
    val mirrored: Boolean,
)

/**
 * An open iOS camera's pictures and recordings, for the shared session: pictures through
 * [photos], recordings through what [outputs] adds to the capture session, both shaped as
 * [view] says the viewfinder shows the camera. Pictures are JPEG and recordings QuickTime, as
 * Apple's camera records them.
 */
internal class IosCameraCapture(
    /** The session's photo pipeline, or null where it took none, so pictures are unsupported. */
    photos: PhotoOutput?,
    /** Adds a recording's outputs to the session, with sound where it's asked for. */
    private val outputs: (audio: Boolean) -> RecordingOutputs?,
    /** How the viewfinder shows the camera now. */
    private val view: () -> CaptureView,
    /** Whether the device has a microphone a recording can take sound from. */
    val hasMicrophone: Boolean = false,
    /** The clock the outputs stamp buffers on. */
    clock: CaptureClock = HostClock,
    /** Makes the recordings' writers. */
    writers: MovieWriters = AvfMovieWriters,
    /** Keeps the app running while a recording finishes its file. */
    background: BackgroundTasks = UiKitBackgroundTasks,
    /** Writes the files. */
    io: MediaIo = MediaIo(),
    /** Where the device is, for captures tagged with it, which closing the camera stops. */
    private val deviceLocation: DeviceLocation = NoDeviceLocation,
    /** The camera's angle of view across its frames' longer side now, or null where unknown. */
    private val fieldOfView: () -> Float? = { null },
) : CameraCapture, AutoCloseable {
    /**
     * The look and overlays the preview draws, which every picture and every frame recorded from
     * now on is drawn on by, or null for none. Set from any thread.
     */
    @Volatile
    var effects: CoreImageEffects? = null

    /**
     * The camera's exposure bias, which an exposure bracket steps, or null where it can't be
     * set, so brackets aren't implemented. Set once the camera is configured.
     */
    @Volatile
    var exposure: DeviceSettings? = null

    /** Takes the pictures, or null without a photo pipeline. */
    private val stills = photos?.let { output ->
        IosStillCapture(output, { view().orientation }, io) { effects }
    }

    /** Whether it takes pictures. */
    val takesPictures: Boolean
        get() = stills != null

    /** Whether the camera has a flash, as the photo pipeline knows once the session runs. */
    val canFlash: Boolean
        get() = stills?.canFlash == true

    /** Where the camera takes motion photos, from its Live Photos. */
    val motionPhotoSupport: LivePhotoSupport
        get() = stills?.livePhotos ?: LivePhotoSupport.NEVER

    /** Whether each JPEG is a motion photo now. Set on the session queue, read from any thread. */
    @Volatile
    private var motionPhotos = false

    /**
     * Makes each JPEG from now on a motion photo, or a still alone, turning the camera's Live
     * Photos on or off. On the session queue, as that reconfigures the session.
     *
     * Moving the session's preset changes the frames a recording under way is writing, so
     * motion photos that need it don't start during one, and stopping them during one leaves the
     * session in the photo preset until they're next turned on and off.
     *
     * @throws ControlException where the camera takes no Live Photos, or can't in the format the
     *   app chose, or where taking them moves the session's preset while a recording runs.
     */
    fun setMotionPhoto(enabled: Boolean) {
        val stills = stills
        val combination = ControlException(ControlFailure.Unavailable(UnavailableReason.Combination))
        when (motionPhotoSupport) {
            LivePhotoSupport.NOW -> Unit
            LivePhotoSupport.PHOTO_PRESET -> if (enabled && recording()) throw combination
            LivePhotoSupport.NOT_IN_FORMAT -> if (enabled) throw combination
            LivePhotoSupport.NEVER -> if (enabled) throw ControlException(ControlFailure.Unsupported)
        }
        if (stills == null || !stills.setLivePhotos(enabled, keepPreset = recording())) {
            if (enabled) throw ControlException(ControlFailure.Unsupported)
        }
        motionPhotos = enabled
    }

    /** Makes the recordings. */
    private val recorder = IosMovieRecorder(clock, writers, io, background)

    /**
     * Where recordings run. They outlive the call that starts them and end themselves, closing
     * included, so nothing cancels it.
     */
    private val recordings = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Guards [active]. */
    private val lock = NSLock()

    /** The recording under way, which closing the camera stops. */
    private var active: IosRecording? = null

    override val videoType: MimeType = recorder.videoType

    /** What the camera's photo pipeline encodes pictures in, as it knows once the session runs. */
    val codecs: Set<PhotoCodec>
        get() = stills?.codecs.orEmpty()

    override suspend fun takePicture(
        path: String,
        options: PictureOptions,
        format: PictureFormat,
    ): MediaOrientation {
        val stills = stills ?: throw CaptureException(CaptureFailure.Unsupported)
        return captureFailures { stills.takePicture(path, stillRequest(stills, options, format)) }
    }

    override fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture> {
        val stills = stills ?: throw CaptureException(CaptureFailure.Unsupported)
        return stills.burst(directory, count, stillRequest(stills, options, format))
            .map { BurstPicture(it.path, it.orientation) }
            .catch { throw (it as? IosCaptureException)?.let(::captureException) ?: it }
    }

    override fun takeExposureBracket(
        directory: String,
        steps: List<Float>,
        options: PictureOptions,
        compensation: Float,
    ): Flow<BurstPicture> {
        val stills = stills ?: throw CaptureException(CaptureFailure.Unsupported)
        val exposure = exposure ?: throw CaptureException(CaptureFailure.NotImplemented)
        if (options.flash == FlashMode.ON) throw CaptureException(CaptureFailure.Unsupported)
        val unlit = PictureOptions(FlashMode.OFF, options.quality, options.location)
        val request = stillRequest(stills, unlit, PictureFormat.JPEG)
        return flow {
            try {
                for ((index, step) in steps.withIndex()) {
                    // Returns once frames come with the bias, so each picture is exposed at it.
                    exposure.setExposureBias(step.coerceIn(exposure.exposureBiases))
                    val path = "${directory.trimEnd('/')}/bracket-$index.jpg"
                    emit(BurstPicture(path, stills.takePicture(path, request)))
                }
            } finally {
                withContext(NonCancellable) {
                    exposure.setExposureBias(compensation.coerceIn(exposure.exposureBiases))
                }
            }
        }.catch { throw (it as? IosCaptureException)?.let(::captureException) ?: it }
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
        val sound = options.audio && !slowMotion
        val added = outputs(sound) ?: throw CaptureException(CaptureFailure.Unsupported)
        // The recording's drawn frames, while effects draw on them.
        val grades = PixelPool()
        try {
            val audio = if (sound) {
                added.audioFormat ?: throw CaptureException(CaptureFailure.Unsupported)
            } else {
                null
            }
            val shown = view()
            added.lock(shown.orientation)
            // The outputs turn the frames upright, so the crop is turned with them.
            val crop = shown.visibleFrame?.let { uprightRect(it, shown.rotationDegrees, shown.mirrored) }
            val stamped = if (slowMotion) SLOW_MOTION_PLAYBACK_RATE else mode.frameRate
            val request = MovieRequest(
                // HDR and log frames are 10 bits, which HEVC carries and H.264 doesn't.
                codec = if (mode.dynamicRange == DynamicRange.SDR) VideoCodec.H264 else VideoCodec.HEVC,
                frameRate = stamped?.toDouble() ?: 30.0,
                slowdown = mode.slowdown,
                steadyRate = stamped,
                audio = audio,
                maxDurationNanos = options.maxDuration?.inWholeNanoseconds,
                maxBytes = options.maxBytes,
                crop = crop,
                lines = linesOf(options.quality),
                metadata = CaptureMetadata(placeOf(options.location)),
            )
            val recording = captureFailures {
                recorder.startRecording(path, request, recordings) {
                    added.send(DrawnSink(it, grades, crop) { effects })
                }
            }
            lock.lock()
            active = recording
            lock.unlock()
            return Started(recording, added, grades)
        } catch (t: Throwable) {
            added.close()
            grades.close()
            throw t
        }
    }

    /** Whether a recording is under way. */
    private fun recording(): Boolean {
        lock.lock()
        val recording = active
        lock.unlock()
        return recording != null && recording.state.value != MovieState.ENDED
    }

    /**
     * A JPEG through ImageIO, as a processed picture is written: upright, taken now, its size,
     * and where [location] says.
     */
    override suspend fun writePanorama(picture: ArgbPicture, path: String, location: CaptureLocation) {
        val place = placeOf(location)
        withContext(Dispatchers.Default) {
            val formatter = NSDateFormatter().apply {
                dateFormat = EXIF_DATE
                locale = NSLocale(localeIdentifier = "en_US_POSIX")
            }
            val properties = mutableMapOf<Any?, Any?>(
                PhotoKeys.orientation to NSNumber(int = MediaOrientation.NORMAL.exifValue),
                PhotoKeys.quality to NSNumber(double = IosPictureProcessing.QUALITY),
                PhotoKeys.exif to mapOf<Any?, Any?>(
                    PhotoKeys.exifWidth to NSNumber(int = picture.width),
                    PhotoKeys.exifHeight to NSNumber(int = picture.height),
                    PhotoKeys.dateTimeOriginal to formatter.stringFromDate(NSDate()),
                ),
            )
            place?.let { properties[PhotoKeys.gps] = gpsProperties(it) }
            IosPictureProcessing.writeJpeg(picture, path, properties)
        }
    }

    override suspend fun frameFieldOfView(): Float? = fieldOfView()

    /** Stops the recording under way, keeping what it recorded, as the camera closes. */
    override fun close() {
        lock.lock()
        val recording = active
        lock.unlock()
        recording?.stop()
        deviceLocation.close()
    }

    /** Where a capture tagged as [location] says it was taken, or null to say nothing. */
    private fun placeOf(location: CaptureLocation): GeoLocation? = when (location) {
        CaptureLocation.Device -> deviceLocation.current()
        CaptureLocation.None -> null
        is CaptureLocation.Given -> location.location
    }

    /** A picture's request for [options], on [stills]' camera. */
    private fun stillRequest(
        stills: IosStillCapture,
        options: PictureOptions,
        format: PictureFormat,
    ): StillRequest {
        val flash = when (options.flash) {
            FlashMode.OFF -> PhotoFlash.OFF
            FlashMode.ON -> PhotoFlash.ON
            // Never fires on a camera without one, which is all automatic can mean there.
            FlashMode.AUTO -> if (stills.canFlash) PhotoFlash.AUTO else PhotoFlash.OFF
        }
        return StillRequest(
            codec = when (format) {
                PictureFormat.HEIF -> PhotoCodec.HEIF
                PictureFormat.RAW -> PhotoCodec.RAW
                // Ultra HDR never gets this far: its capability says it's not implemented here.
                PictureFormat.JPEG, PictureFormat.PNG, PictureFormat.ULTRA_HDR -> PhotoCodec.JPEG
            },
            png = format == PictureFormat.PNG,
            motion = motionPhotos && format == PictureFormat.JPEG,
            flash = flash,
            crop = view().visibleFrame,
            lines = linesOf(options.quality),
            metadata = CaptureMetadata(placeOf(options.location)),
        )
    }

    /**
     * Hands [sink] each frame drawn on by the effects [effects] gives as it comes, so a look or
     * overlays set during a recording draw on the rest of it, and the sound as it is. A frame Core
     * Image can't draw on, which a camera whose capabilities say it draws them doesn't make, goes
     * as it is rather than leave a gap in the movie.
     */
    private class DrawnSink(
        /** Where the buffers go. */
        private val sink: SampleSink,
        /** Where the drawn frames are drawn. */
        private val pool: PixelPool,
        /**
         * The part of each upright frame the recording keeps, which the viewfinder shows, in
         * fractions of it, or null for all of it.
         */
        private val visible: Rect?,
        /** The effects now, or null for none. */
        private val effects: () -> CoreImageEffects?,
    ) : SampleSink {
        override fun video(buffer: MediaBuffer) {
            val graded = effects()?.let { buffer.drawn(it, visible, pool) }
            if (graded == null) {
                sink.video(buffer)
                return
            }
            graded.use { sink.video(it) }
        }

        override fun audio(buffer: MediaBuffer) = sink.audio(buffer)
    }

    /** A recording the session drives, with the outputs it takes from, which it closes. */
    private inner class Started(
        /** The recording. */
        private val recording: IosRecording,
        /** Its outputs. */
        private val added: RecordingOutputs,
        /** Where its graded frames are drawn. */
        private val grades: PixelPool,
    ) : PlatformRecording {
        override suspend fun pause() {
            if (!recording.pause() && recording.state.value != MovieState.PAUSED) {
                throw CaptureException(CaptureFailure.CameraClosed)
            }
        }

        override suspend fun resume() {
            recording.resume()
        }

        override fun stop() = recording.stop()

        override suspend fun finished(): MediaOrientation {
            try {
                captureFailures { recording.finished() }.close()
                return MediaOrientation.NORMAL
            } catch (e: CancellationException) {
                recording.cancel()
                throw e
            } finally {
                added.send(null)
                added.close()
                grades.close()
                lock.lock()
                if (active === recording) active = null
                lock.unlock()
            }
        }
    }

    private companion object {
        /** EXIF's date and time, local, as a date formatter writes it. */
        const val EXIF_DATE = "yyyy:MM:dd HH:mm:ss"

        /** Runs [block], telling its failures as the shared session does. */
        inline fun <T> captureFailures(block: () -> T): T = try {
            block()
        } catch (e: IosCaptureException) {
            throw captureException(e)
        } catch (e: MediaException) {
            throw CaptureException(CaptureFailure.WriteFailed(e.failure))
        }

        /** [e] as the shared session says it. */
        fun captureException(e: IosCaptureException): CaptureException =
            CaptureException(failureOf(e.failure))

        /** [failure] as the shared session says it. */
        fun failureOf(failure: IosCaptureFailure): CaptureFailure = when (failure) {
            is IosCaptureFailure.Unsupported -> CaptureFailure.Unsupported
            is IosCaptureFailure.CameraFailed -> when (failure.code) {
                AVErrorSessionNotRunning, AVErrorDeviceWasDisconnected, AVErrorDeviceNotConnected ->
                    CaptureFailure.CameraClosed
                AVErrorDeviceInUseByAnotherApplication, AVErrorDeviceAlreadyUsedByAnotherSession ->
                    CaptureFailure.Unavailable(
                        UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP))
                else -> CaptureFailure.SystemError(failure.code.toInt())
            }
            // The camera sent nothing, as a camera that has stopped sends nothing.
            IosCaptureFailure.NothingRecorded -> CaptureFailure.CameraClosed
            IosCaptureFailure.EncodeFailed -> CaptureFailure.SystemError(0)
        }

        /** The most lines [quality] allows, or null for the camera's own size. */
        fun linesOf(quality: CaptureQuality): Int? = when (quality) {
            CaptureQuality.LOW -> 480
            CaptureQuality.MEDIUM -> 720
            CaptureQuality.HIGH -> 1080
            CaptureQuality.MAX -> null
        }
    }
}
