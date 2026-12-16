package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.view.camera.Bracket
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Exif
import com.xlythe.view.camera.MediaTags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pictures, bursts and recordings through camera-view's own capture, on whichever backend the
 * view runs: each is the view's takePicture, startBurst or startRecording into the file the
 * session names, with the options set on the view just before.
 *
 * What's captured is what the viewfinder shows, as camera-view keeps it: a front camera's capture
 * is mirrored as its preview is, and the view takes the shape [BridgedCameraView.place] gives it.
 * camera-view can't stop a picture once it's taken, so a picture given up is deleted as it lands;
 * a recording given up is stopped, and deleted as it lands.
 *
 * Everything that touches the view runs on the main thread.
 */
internal class CameraViewCapture(
    /** The view that captures. */
    private val view: BridgedCameraView,
    /** Whether the open this belongs to still has the view, so it may capture. */
    private val isCurrent: () -> Boolean,
    /** Where the microphone permission stands, for a recording refused without it. */
    private val microphone: () -> PermissionStatus,
) : CameraCapture {
    /**
     * The main thread's handler, for what's asked from elsewhere. Not the view's own, which runs
     * nothing while the view is off screen.
     */
    private val main = Handler(Looper.getMainLooper())

    /**
     * A recording given up whose file camera-view may still be finishing, which the camera can
     * take nothing else beside until it has. Set on any thread as it's given up, and cleared on
     * the main thread.
     */
    @Volatile
    private var finishing: Recording? = null

    override val videoType: MimeType
        get() = MimeType.MP4

    override suspend fun takePicture(
        path: String,
        options: PictureOptions,
        format: PictureFormat,
    ): MediaOrientation {
        val file = File(path)
        // A PNG is the camera's JPEG written again, so the JPEG lands beside it first.
        val taken = if (format == PictureFormat.PNG) File("$path.jpg") else file
        try {
            val result = withContext(Dispatchers.Main.immediate) {
                awaitFinishing()
                requireOpen()
                if (view.isRecording) {
                    // A picture beside a recording is a still of it, in the recording's settings,
                    // which a flash can't light. Its location is the recording's too: camera-view
                    // tags a recording again as it finishes, from the view's tagging then.
                    if (options.flash == FlashMode.ON) throw CaptureException(CaptureFailure.Unsupported)
                    setFormatBesideRecording(format)
                } else {
                    view.flash = options.flash.toCameraView()
                    setQuality(options.quality)
                    tagWith(options.location)
                    view.pictureFormat = format.toCameraView()
                }
                withJpegQualityFor(format) {
                    suspendCancellableCoroutine { continuation ->
                        view.takePicture(taken) { result ->
                            // Taken after it was given up: deleted, as nothing will move it into place.
                            if (!continuation.isActive) {
                                if (result is CaptureResult.Success) taken.delete()
                            } else {
                                continuation.resume(result)
                            }
                        }
                    }
                }
            }
            return when (result) {
                is CaptureResult.Success -> if (taken === file) {
                    orientationOf(result.metadata, file)
                } else {
                    writePng(taken, file)
                    MediaOrientation.NORMAL
                }
                is CaptureResult.Failure -> throw CaptureException(failureOf(result.error), result.error)
            }
        } finally {
            if (taken !== file) taken.delete()
        }
    }

    override fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture> =
        callbackFlow {
            awaitFinishing()
            requireOpen()
            // camera-view never fires the flash in a burst, so automatic flash takes each picture
            // without, and a flash that must fire can't.
            if (options.flash == FlashMode.ON) throw CaptureException(CaptureFailure.Unsupported)
            setQuality(options.quality)
            tagWith(options.location)
            view.pictureFormat = format.toCameraView()
            // Held for the whole burst, which reads it as each picture is taken.
            val quality = view.pictureQuality
            if (format == PictureFormat.PNG) view.pictureQuality = MAX_JPEG_QUALITY
            // How many pictures have landed, and whether the burst has finished, after which
            // stopping it would stop another. Both on the main thread.
            var landed = 0
            var finished = false
            view.startBurst(File(directory), count, object : CameraView.OnBurstListener {
                override fun onBurstImageCaptured(file: File) {
                    landed++
                    // Landed after the collector stopped: nothing will move it anywhere.
                    if (trySend(file).isFailure) file.delete()
                }

                override fun onBurstFinished(count: Int) {
                    finished = true
                    if (landed == 0 && count == 0) {
                        // camera-view refuses a burst it can't start by finishing it at once.
                        val failure = if (isCurrent() && view.isOpen) {
                            CaptureFailure.SystemError(0)
                        } else {
                            CaptureFailure.CameraClosed
                        }
                        close(CaptureException(failure))
                    } else {
                        close()
                    }
                }
            })
            awaitClose {
                main.post {
                    if (!finished) view.stopBurst()
                    view.pictureQuality = quality
                }
            }
        }
            .flowOn(Dispatchers.Main.immediate)
            .map { file ->
                if (format != PictureFormat.PNG) return@map BurstPicture(file.path, orientationOf(null, file))
                // Written again beside it, as a PNG, in place of the JPEG.
                val png = File(file.parentFile, file.nameWithoutExtension + ".png")
                try {
                    writePng(file, png)
                } finally {
                    file.delete()
                }
                BurstPicture(png.path, MediaOrientation.NORMAL)
            }

    override fun takeExposureBracket(
        directory: String,
        steps: List<Float>,
        options: PictureOptions,
        compensation: Float,
    ): Flow<BurstPicture> =
        // camera-view puts back the settings a bracket steps once it ends.
        callbackFlow {
            awaitFinishing()
            requireOpen()
            if (options.flash == FlashMode.ON) throw CaptureException(CaptureFailure.Unsupported)
            view.flash = CameraView.Flash.OFF
            setQuality(options.quality)
            tagWith(options.location)
            view.pictureFormat = PictureFormat.JPEG.toCameraView()
            // How many pictures have landed. On the main thread.
            var landed = 0
            val bracket = Bracket.exposure(*steps.toFloatArray())
            view.takeBracket(File(directory), bracket, object : Bracket.Callback {
                override fun onBracketImageCaptured(file: File, step: Float) {
                    landed++
                    // Landed after the collector stopped: nothing will move it anywhere.
                    if (trySend(file).isFailure) file.delete()
                }

                override fun onBracketFinished(count: Int) {
                    if (landed == 0 && count == 0) {
                        // camera-view refuses a bracket it can't start by finishing it at once.
                        val failure = if (isCurrent() && view.isOpen) {
                            CaptureFailure.SystemError(0)
                        } else {
                            CaptureFailure.CameraClosed
                        }
                        close(CaptureException(failure))
                    } else {
                        close()
                    }
                }
            })
            // camera-view can't stop a bracket part way; the rest land and are deleted.
            awaitClose()
        }
            .flowOn(Dispatchers.Main.immediate)
            .map { file -> BurstPicture(file.path, orientationOf(null, file)) }

    /**
     * A JPEG through Android's encoder, tagged through camera-view's EXIF writer as its own
     * pictures are: taken now, on this device, and where its location tagging says, or the place
     * [location] gives.
     */
    override suspend fun writePanorama(picture: ArgbPicture, path: String, location: CaptureLocation) {
        val place = withContext(Dispatchers.Main.immediate) {
            tagWith(location)
            if (location == CaptureLocation.None) null else view.captureLocation()
        }
        withContext(Dispatchers.IO) {
            try {
                val bitmap = Bitmap.createBitmap(
                    picture.pixels, picture.width, picture.height, Bitmap.Config.ARGB_8888)
                try {
                    File(path).outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.JPEG, PANORAMA_QUALITY, it)
                    }
                } finally {
                    bitmap.recycle()
                }
                val exif = Exif(File(path))
                exif.attachTimestamp()
                exif.attachCaptureDevice(view.context)
                if (place != null) exif.attachLocation(place)
                exif.save()
                // camera-view's writer leaves the orientation out where nothing turned the pixels.
                val file = File(path)
                val bytes = file.readBytes()
                ExifBlock.fromPicture(bytes)?.let { block ->
                    file.writeBytes(ExifBlock.withExif(bytes, block.reoriented(MediaOrientation.NORMAL)))
                }
            } catch (e: IOException) {
                throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
            } catch (e: OutOfMemoryError) {
                throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
            }
        }
    }

    /** The wider of camera-view's angles of view at the zoom set, the frames' longer side's. */
    override suspend fun frameFieldOfView(): Float? = withContext(Dispatchers.Main.immediate) {
        maxOf(view.horizontalFieldOfView, view.verticalFieldOfView).takeIf { it > 0f }
    }

    override suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording {
        val recording = withContext(Dispatchers.Main.immediate) {
            awaitFinishing()
            requireOpen()
            setQuality(options.quality)
            view.maxVideoDuration =
                options.maxDuration?.inWholeMilliseconds ?: CameraView.INDEFINITE_VIDEO_DURATION.toLong()
            view.maxVideoSize = options.maxBytes ?: CameraView.INDEFINITE_VIDEO_SIZE.toLong()
            view.soundWanted = options.audio
            tagWith(options.location)
            val recording = Recording(File(path))
            view.recordingStarted = recording::started
            record(recording, options.audio)
            recording
        }
        // camera-view returns before the camera is set up to record; the recording starts once
        // its recorder takes frames.
        recording.awaitStart()
        return recording
    }

    /**
     * Starts camera-view's [recording], which with [audio] needs the microphone's permission.
     *
     * @throws CaptureException where it records sound without the permission.
     */
    private fun record(recording: Recording, audio: Boolean) {
        if (audio && ContextCompat.checkSelfPermission(view.context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw CaptureException(microphoneRefused())
        }
        try {
            view.record(recording.file, recording)
        } catch (e: SecurityException) {
            // The microphone, which the system can take away at any moment.
            throw CaptureException(microphoneRefused(), e)
        }
    }

    /**
     * Waits, on the main thread, for a recording given up to finish: the session counts it ended
     * once it's given up, but camera-view refuses another recording until its file is finished.
     */
    private suspend fun awaitFinishing() {
        while (true) {
            val recording = finishing ?: return
            recording.awaitEnd()
            if (finishing === recording) finishing = null
        }
    }

    /** Throws [CaptureFailure.CameraClosed] unless the camera is open and this open's. */
    private fun requireOpen() {
        if (!isCurrent() || !view.isOpen) throw CaptureException(CaptureFailure.CameraClosed)
    }

    /**
     * Sets the format of a picture beside the recording under way where that needs no new
     * session, which would cost the recording: the camera's JPEG, and what's encoded from it.
     * A recording keeps the camera's own formats out, which the session's capabilities say, so
     * what the view was left in before it can be only one of those or the format asked for.
     */
    @MainThread
    private fun setFormatBesideRecording(format: PictureFormat) {
        val wanted = format.toCameraView()
        val fromJpeg = setOf(CameraView.PictureFormat.JPEG, CameraView.PictureFormat.HEIF)
        when {
            view.pictureFormat == wanted -> Unit
            view.pictureFormat in fromJpeg && wanted in fromJpeg -> view.pictureFormat = wanted
            else -> throw CaptureException(CaptureFailure.Unavailable(UnavailableReason.Combination))
        }
    }

    /**
     * Runs [take] with the view's JPEG at the highest quality where [format] is written from it
     * again as a PNG, so the PNG loses as little as the camera's JPEG can, and puts the quality
     * back after.
     */
    @MainThread
    private suspend fun <T> withJpegQualityFor(format: PictureFormat, take: suspend () -> T): T {
        if (format != PictureFormat.PNG) return take()
        val quality = view.pictureQuality
        view.pictureQuality = MAX_JPEG_QUALITY
        try {
            return take()
        } finally {
            view.pictureQuality = quality
        }
    }

    /**
     * Tags the captures that follow as [location] says, through camera-view's own writers: its
     * location tagging for [CaptureLocation.Device] and [CaptureLocation.None], and the place
     * given for [CaptureLocation.Given].
     */
    private fun tagWith(location: CaptureLocation) {
        view.tagCapturesWith((location as? CaptureLocation.Given)?.location?.toAndroid())
        view.isLocationTaggingEnabled = location != CaptureLocation.None
    }

    /**
     * Sets the size captures are taken at. Changing it reconfigures the camera, which briefly
     * interrupts the preview, so it's set only where it changes.
     */
    private fun setQuality(quality: CaptureQuality) {
        val asked = quality.toCameraView()
        if (view.quality != asked) view.quality = asked
    }

    /** What camera-view's [error] means for a capture. */
    private fun failureOf(error: CameraError): CaptureFailure = when (error) {
        is CameraError.UnsupportedFeature -> CaptureFailure.Unsupported
        is CameraError.StorageFull -> CaptureFailure.WriteFailed(MediaFailure.StorageFull)
        is CameraError.CameraDisconnected -> CaptureFailure.CameraClosed
        is CameraError.PermissionDenied -> when (error.permission) {
            Manifest.permission.RECORD_AUDIO -> microphoneRefused()
            Manifest.permission.CAMERA -> CaptureFailure.Unavailable(
                UnavailableReason.PermissionRequired(Permission.CAMERA, PermissionStatus.DENIED))
            else -> CaptureFailure.WriteFailed(MediaFailure.AccessDenied)
        }
        is CameraError.CameraBusy -> CaptureFailure.Unavailable(
            UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP))
        // What a capture is told when the camera closes under it.
        is CameraError.Cancelled -> CaptureFailure.CameraClosed
        is CameraError.Unknown -> (error.cause as? IOException)
            ?.let { CaptureFailure.WriteFailed(it.toMediaFailure()) }
            ?: CaptureFailure.SystemError(0)
    }

    /** Why a recording with sound was refused: the microphone's permission. */
    private fun microphoneRefused(): CaptureFailure = CaptureFailure.Unavailable(
        UnavailableReason.PermissionRequired(
            Permission.MICROPHONE,
            microphone().takeIf { it != PermissionStatus.GRANTED } ?: PermissionStatus.DENIED))

    /** One recording camera-view is making, and how it ended once it has. */
    private inner class Recording(
        /** The file it records into. */
        val file: File,
    ) : PlatformRecording, CameraView.OnCaptureResultListener {
        /** How it ended, as camera-view says once it has. */
        private val result = CompletableDeferred<CaptureResult>()

        /** Completes once the recorder takes frames, or fails with why it never will. */
        private val start = CompletableDeferred<Unit>()

        /**
         * Whether the session gave it up, so what it wrote goes as it lands. Written on any
         * thread, read on the main thread.
         */
        @Volatile
        private var abandoned = false

        override fun onCaptureResult(result: CaptureResult) {
            // Given up: whatever the recorder left, finished or not, goes.
            if (abandoned) file.delete()
            if (result is CaptureResult.Failure) {
                start.completeExceptionally(CaptureException(failureOf(result.error), result.error))
            } else {
                start.complete(Unit)
            }
            this.result.complete(result)
        }

        /** Waits for camera-view to say how it ended, without giving it up. */
        suspend fun awaitEnd() {
            result.join()
        }

        /** Records that the recorder takes frames. */
        fun started() {
            start.complete(Unit)
        }

        /**
         * Waits for the recorder to take frames. Cancelling the caller gives the recording up.
         *
         * @throws CaptureException where it ended before it started.
         */
        suspend fun awaitStart() {
            try {
                start.await()
            } catch (e: CancellationException) {
                abandon()
                throw e
            }
        }

        override suspend fun pause(): Unit = withContext(Dispatchers.Main.immediate) {
            if (!running()) return@withContext
            // camera-view leaves a recording it can't pause recording, without a word.
            if (!view.isRecordingPauseSupported) throw CaptureException(CaptureFailure.Unsupported)
            view.pauseRecording()
            if (!view.isRecordingPaused) throw CaptureException(CaptureFailure.Unsupported)
        }

        override suspend fun resume(): Unit = withContext(Dispatchers.Main.immediate) {
            if (running()) view.resumeRecording()
        }

        override fun stop() {
            main.post { if (running()) view.stopRecording() }
        }

        override suspend fun finished(): MediaOrientation {
            val ended = try {
                result.await()
            } catch (e: CancellationException) {
                abandon()
                throw e
            }
            return when (ended) {
                is CaptureResult.Success -> orientationOf(ended.metadata, file)
                is CaptureResult.Failure -> throw CaptureException(failureOf(ended.error), ended.error)
            }
        }

        /** Gives the recording up: stops it, and deletes what it wrote as that lands. */
        private fun abandon() {
            abandoned = true
            // Before the session lets the next capture ask for the camera.
            if (!result.isCompleted) finishing = this
            stop()
        }

        /** Whether this is the recording the view is making, on the main thread. */
        private fun running(): Boolean = !result.isCompleted && view.isRecording
    }

    internal companion object {
        /** The highest quality camera-view writes a JPEG at, which a PNG is written from. */
        private const val MAX_JPEG_QUALITY = 100

        /** The quality a panorama is encoded at, as camera-view encodes a picture at high quality. */
        private const val PANORAMA_QUALITY = 95

        /** As camera-view says it: a PNG is written from the camera's JPEG. */
        fun PictureFormat.toCameraView(): CameraView.PictureFormat = when (this) {
            PictureFormat.JPEG, PictureFormat.PNG -> CameraView.PictureFormat.JPEG
            PictureFormat.HEIF -> CameraView.PictureFormat.HEIF
            PictureFormat.RAW -> CameraView.PictureFormat.RAW
            PictureFormat.ULTRA_HDR -> CameraView.PictureFormat.ULTRA_HDR
        }

        /**
         * Writes the JPEG at [jpeg] to [png] as a PNG, its pixels turned upright as the JPEG's
         * EXIF says, with the JPEG's EXIF marked upright: the place it was taken and the rest.
         *
         * @throws CaptureException where the JPEG can't be read or the PNG written.
         */
        suspend fun writePng(jpeg: File, png: File) = withContext(Dispatchers.IO) {
            try {
                val bytes = jpeg.readBytes()
                val stored = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError))
                val upright = upright(stored, exifOrientationOf(bytes))
                if (upright !== stored) stored.recycle()
                val encoded = try {
                    ByteArrayOutputStream().use {
                        upright.compress(Bitmap.CompressFormat.PNG, MAX_JPEG_QUALITY, it)
                        it.toByteArray()
                    }
                } finally {
                    upright.recycle()
                }
                png.writeBytes(uprightPngWithExifOf(bytes, encoded, upright.width, upright.height))
            } catch (e: IOException) {
                throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
            } catch (e: OutOfMemoryError) {
                throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
            }
        }

        /**
         * [stored] turned and mirrored upright as EXIF [orientation] says, or [stored] itself
         * where it's upright already.
         */
        private fun upright(stored: Bitmap, orientation: Int): Bitmap {
            val matrix = Matrix()
            when (orientation) {
                2 -> matrix.setScale(-1f, 1f)
                3 -> matrix.setRotate(180f)
                4 -> matrix.setScale(1f, -1f)
                5 -> matrix.apply { setRotate(90f); postScale(-1f, 1f) }
                6 -> matrix.setRotate(90f)
                7 -> matrix.apply { setRotate(-90f); postScale(-1f, 1f) }
                8 -> matrix.setRotate(-90f)
                else -> return stored
            }
            return Bitmap.createBitmap(stored, 0, 0, stored.width, stored.height, matrix, true)
        }

        /** As camera-view says it. */
        fun FlashMode.toCameraView(): CameraView.Flash = when (this) {
            FlashMode.OFF -> CameraView.Flash.OFF
            FlashMode.ON -> CameraView.Flash.ON
            FlashMode.AUTO -> CameraView.Flash.AUTO
        }

        /**
         * As Android's Location, for camera-view's writers, with no provider: no fix of the
         * system's is behind it. The altitude is above sea level on both sides.
         */
        fun GeoLocation.toAndroid(): Location = Location(null as String?).also { fix ->
            fix.latitude = latitude
            fix.longitude = longitude
            altitude?.let {
                fix.altitude = it
                if (Build.VERSION.SDK_INT >= 34) fix.mslAltitudeMeters = it
            }
            accuracy?.let { fix.accuracy = it }
            speed?.let { fix.speed = it }
            bearing?.let { fix.bearing = it }
            time?.let { fix.time = it }
        }

        /** As camera-view says it. */
        fun CaptureQuality.toCameraView(): CameraView.Quality = when (this) {
            CaptureQuality.LOW -> CameraView.Quality.LOW
            CaptureQuality.MEDIUM -> CameraView.Quality.MEDIUM
            CaptureQuality.HIGH -> CameraView.Quality.HIGH
            CaptureQuality.MAX -> CameraView.Quality.MAX
        }

        /**
         * How the capture in [file] turns upright, from the [metadata] camera-view read back or
         * else from the file. camera-view mirrors before it turns, and the shared orientation
         * after, so a mirrored turn goes the other way round.
         */
        suspend fun orientationOf(metadata: MediaTags?, file: File): MediaOrientation {
            val tags = metadata ?: withContext(Dispatchers.IO) {
                try {
                    MediaTags.open(file)
                } catch (e: IOException) {
                    null
                }
            } ?: return MediaOrientation.NORMAL
            val mirrored = tags.isMirrored
            val turn = if (mirrored) (360 - tags.rotation) % 360 else tags.rotation
            return MediaOrientation.entries.firstOrNull {
                it.isMirrored == mirrored && it.rotationDegrees == turn
            } ?: MediaOrientation.NORMAL
        }
    }
}
