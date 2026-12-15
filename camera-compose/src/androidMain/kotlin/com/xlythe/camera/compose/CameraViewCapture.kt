package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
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

    override val pictureType: MimeType
        get() = MimeType.JPEG

    override val videoType: MimeType
        get() = MimeType.MP4

    override suspend fun takePicture(path: String, options: PictureOptions): MediaOrientation {
        val file = File(path)
        val result = withContext(Dispatchers.Main.immediate) {
            awaitFinishing()
            requireOpen()
            if (view.isRecording) {
                // A picture beside a recording is a still of it, in the recording's settings,
                // which a flash can't light. Its location is the recording's too: camera-view
                // tags a recording again as it finishes, from the view's tagging then.
                if (options.flash == FlashMode.ON) throw CaptureException(CaptureFailure.Unsupported)
            } else {
                view.flash = options.flash.toCameraView()
                setQuality(options.quality)
                tagWith(options.location)
            }
            suspendCancellableCoroutine { continuation ->
                view.takePicture(file) { result ->
                    // Taken after it was given up: deleted, as nothing will move it into place.
                    if (!continuation.isActive) {
                        if (result is CaptureResult.Success) file.delete()
                    } else {
                        continuation.resume(result)
                    }
                }
            }
        }
        return when (result) {
            is CaptureResult.Success -> orientationOf(result.metadata, file)
            is CaptureResult.Failure -> throw CaptureException(failureOf(result.error), result.error)
        }
    }

    override fun takeBurst(directory: String, count: Int, options: PictureOptions): Flow<BurstPicture> =
        callbackFlow {
            awaitFinishing()
            requireOpen()
            // camera-view never fires the flash in a burst, so automatic flash takes each picture
            // without, and a flash that must fire can't.
            if (options.flash == FlashMode.ON) throw CaptureException(CaptureFailure.Unsupported)
            setQuality(options.quality)
            tagWith(options.location)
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
                main.post { if (!finished) view.stopBurst() }
            }
        }
            .flowOn(Dispatchers.Main.immediate)
            .map { file -> BurstPicture(file.path, orientationOf(null, file)) }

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
