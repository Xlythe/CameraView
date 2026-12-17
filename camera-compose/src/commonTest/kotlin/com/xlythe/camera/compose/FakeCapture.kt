package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import okio.use

/**
 * A camera's capture that a test answers by hand: each picture, burst and recording waits until
 * the test says what the "camera" did, so each test decides the order things happen in.
 */
internal class FakeCapture(
    override val videoType: MimeType = MimeType.MP4,
) : CameraCapture {
    /** Every picture asked for, in order. */
    val pictures = mutableListOf<FakePicture>()

    /** Every burst asked for, in order. */
    val bursts = mutableListOf<FakeBurst>()

    /** Every recording asked for, in order. */
    val recordings = mutableListOf<FakeRecording>()

    /** Every exposure bracket asked for, in order. */
    val brackets = mutableListOf<FakeBracket>()

    /** Every panorama written, by its path, with how wide and tall it was and where it was taken. */
    val panoramas = mutableListOf<Triple<String, Pair<Int, Int>, CaptureLocation>>()

    override suspend fun takePicture(
        path: String,
        options: PictureOptions,
        format: PictureFormat,
    ): MediaOrientation {
        val picture = FakePicture(path, options, format).also { pictures += it }
        try {
            return picture.result.await()
        } catch (e: CancellationException) {
            picture.cancelled = true
            throw e
        }
    }

    override fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture> =
        flow {
            val burst = FakeBurst(directory, count, options, format).also { bursts += it }
            try {
                for (picture in burst.taken) emit(picture)
            } catch (e: CancellationException) {
                burst.cancelled = true
                throw e
            }
        }

    override fun takeExposureBracket(
        directory: String,
        steps: List<Float>,
        options: PictureOptions,
        compensation: Float,
    ): Flow<BurstPicture> =
        flow {
            val bracket = FakeBracket(steps, compensation, FakeBurst(directory, steps.size, options))
            brackets += bracket
            try {
                for (picture in bracket.pictures.taken) emit(picture)
            } catch (e: CancellationException) {
                bracket.pictures.cancelled = true
                throw e
            }
        }

    override suspend fun writePanorama(picture: ArgbPicture, path: String, location: CaptureLocation) {
        panoramas += Triple(path, picture.width to picture.height, location)
        FileSystem.SYSTEM.write(path.toPath()) { write(byteArrayOf(-1, -40, -1, -39)) }
    }

    /** How each recording was asked to be taken, in order. */
    val modes = mutableListOf<VideoMode>()

    override suspend fun startRecording(
        path: String,
        options: RecordingOptions,
        mode: VideoMode,
    ): PlatformRecording {
        modes += mode
        return startRecording(path, options)
    }

    override suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording {
        val recording = FakeRecording(path, options).also { recordings += it }
        try {
            recording.start.await()
        } catch (e: CancellationException) {
            recording.cancelled = true
            throw e
        }
        return recording
    }
}

/** Writes [bytes] to the end of the file at [path], making it where there's none. */
private fun append(path: String, bytes: ByteArray) {
    FileSystem.SYSTEM.appendingSink(path.toPath()).buffer().use { it.write(bytes) }
}

/** One picture the session asked for. */
internal class FakePicture(
    /** Where it's to be written. */
    val path: String,
    /** How it was asked for. */
    val options: PictureOptions,
    /** What it's written as. */
    val format: PictureFormat = PictureFormat.JPEG,
) {
    /** How the "camera" answers. */
    val result = CompletableDeferred<MediaOrientation>()

    /** Whether the session gave it up. */
    var cancelled = false

    /** Writes the first half of [bytes], as a camera does partway through. */
    fun writeHalf(bytes: ByteArray = MediaFixtures.JPEG) {
        append(path, bytes.copyOf(bytes.size / 2))
    }

    /** Writes [bytes] whole and says the picture is taken, turned as [orientation] says. */
    fun succeed(
        bytes: ByteArray = MediaFixtures.JPEG,
        orientation: MediaOrientation = MediaOrientation.ROTATE_90,
    ) {
        FileSystem.SYSTEM.write(path.toPath()) { write(bytes) }
        result.complete(orientation)
    }

    /** Fails the picture for [failure]. */
    fun fail(failure: CaptureFailure) {
        result.completeExceptionally(CaptureException(failure))
    }
}

/** One burst the session asked for. */
internal class FakeBurst(
    /** The folder its pictures go in. */
    val directory: String,
    /** How many pictures were asked for. */
    val count: Int,
    /** How they were asked for. */
    val options: PictureOptions,
    /** What they're written as. */
    val format: PictureFormat = PictureFormat.JPEG,
) {
    /** The pictures taken so far, for the session to collect. */
    val taken = Channel<BurstPicture>(Channel.UNLIMITED)

    /** Whether the session gave it up. */
    var cancelled = false

    /** How many pictures it has taken. */
    private var index = 0

    /** Takes the next picture, as [bytes], and returns its file's path. */
    fun take(bytes: ByteArray = MediaFixtures.JPEG): String {
        val path = "$directory/burst-${index++}.jpg"
        FileSystem.SYSTEM.write(path.toPath()) { write(bytes) }
        taken.trySend(BurstPicture(path, MediaOrientation.ROTATE_90))
        return path
    }

    /** Ends the burst, as the camera does after the last picture. */
    fun end() {
        taken.close()
    }

    /** Fails the burst for [failure]. */
    fun fail(failure: CaptureFailure) {
        taken.close(CaptureException(failure))
    }
}

/** One exposure bracket the session asked for. */
internal class FakeBracket(
    /** The steps it was asked to take, in EV. */
    val steps: List<Float>,
    /** The exposure compensation the camera goes back to after it, in EV. */
    val compensation: Float,
    /** Its pictures, which the test takes one at a time as it does a burst's. */
    val pictures: FakeBurst,
)

/** One recording the session asked for. */
internal class FakeRecording(
    /** Where it's recorded into. */
    val path: String,
    /** How it was asked for. */
    val options: RecordingOptions,
) : PlatformRecording {
    /** Completes once the "camera" records. */
    val start = CompletableDeferred<Unit>()

    /** How the "camera" ends the recording. */
    private val end = CompletableDeferred<MediaOrientation>()

    /** Whether the session gave it up. */
    var cancelled = false

    /** How often it was paused. */
    var pauses = 0
        private set

    /** How often it was resumed. */
    var resumes = 0
        private set

    /** How often a stop took effect: once at most, as asking again does nothing. */
    var stops = 0
        private set

    /**
     * Whether a stop finishes the file at once, as a camera does, or leaves the test to call
     * [finish].
     */
    var finishesOnStop = true

    /** Whether a pause fails, as a camera that won't pause after all does. */
    var refusesPause = false

    /** Starts recording, making the file as a recorder does when it starts. */
    fun begin() {
        append(path, ByteArray(0))
        start.complete(Unit)
    }

    /** Fails the start for [failure]. */
    fun failToStart(failure: CaptureFailure) {
        start.completeExceptionally(CaptureException(failure))
    }

    /** Records [bytes] more of video. */
    fun record(bytes: ByteArray) {
        append(path, bytes)
    }

    /** Finishes the file, as the camera does at a stop or at a limit. */
    fun finish(orientation: MediaOrientation = MediaOrientation.ROTATE_90) {
        end.complete(orientation)
    }

    /** Fails the recording for [failure], with nothing usable written. */
    fun fail(failure: CaptureFailure) {
        end.completeExceptionally(CaptureException(failure))
    }

    override suspend fun pause() {
        if (refusesPause) throw CaptureException(CaptureFailure.Unsupported)
        pauses++
    }

    override suspend fun resume() {
        resumes++
    }

    override fun stop() {
        if (stops > 0) return
        stops++
        if (finishesOnStop) finish()
    }

    override suspend fun finished(): MediaOrientation {
        try {
            return end.await()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        }
    }
}
