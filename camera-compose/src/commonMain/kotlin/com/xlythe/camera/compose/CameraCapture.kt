package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * What an open camera captures, which each platform implements and [CameraSession] drives. The
 * session decides what may run when and checks the camera's [CameraCapabilities] first, writes
 * every file's way to its [MediaDestination], and ends captures as the camera closes or the
 * system interrupts it; the platform only takes pictures and records into the files it's given.
 *
 * Every capture keeps to what the viewfinder shows: a front camera's is mirrored as its preview
 * is, and each is cropped to the part of the frame the viewfinder shows, which
 * [PreviewTransform.visibleFrame] names.
 *
 * The session calls one capture of each kind at a time: pictures and bursts one after another,
 * a picture beside a recording only where [CameraCapabilities.snapshot] allows it.
 */
internal interface CameraCapture {
    /** What a video is written as, such as [MimeType.MP4]. */
    val videoType: MimeType

    /**
     * Takes a picture as [options] say into a new file at [path], written as [format], one
     * [CameraCapabilities.pictureFormats] supports, and returns once the file is complete, with
     * how to turn it upright.
     *
     * Cancelling the caller gives the picture up. A platform that can't stop a picture already
     * under way deletes the file it writes once it has, so nothing is left at [path].
     *
     * @throws CaptureException where the camera fails it.
     */
    suspend fun takePicture(path: String, options: PictureOptions, format: PictureFormat): MediaOrientation

    /**
     * Takes up to [count] pictures in quick succession as [options] say, each into a new file
     * in [directory] written as [format], and emits each as it's complete, in the order taken.
     * The flow completes once there are [count], or earlier where the camera stops the burst.
     * Cancelling the collector stops the burst; the files are the session's, which deletes them.
     *
     * @throws CaptureException where the camera fails it.
     */
    fun takeBurst(
        directory: String,
        count: Int,
        options: PictureOptions,
        format: PictureFormat,
    ): Flow<BurstPicture>

    /**
     * Takes one picture for each of [steps], in order, each exposed that many EV from the
     * exposure the camera meters, without the flash, as [options] otherwise say, each into a new
     * JPEG in [directory], and emits each as it's complete. The flow completes after the last,
     * or earlier where the camera stops the bracket. Cancelling the collector stops it; the files
     * are the session's, which deletes them. Once it ends the camera goes back to
     * [compensation], the exposure compensation the session holds, in EV.
     *
     * @throws CaptureException where the camera fails it, or [CaptureFailure.NotImplemented]
     *  where the platform takes no brackets.
     */
    fun takeExposureBracket(
        directory: String,
        steps: List<Float>,
        options: PictureOptions,
        compensation: Float,
    ): Flow<BurstPicture> = flow { throw CaptureException(CaptureFailure.NotImplemented) }

    /**
     * Starts recording as [options] say into a new file at [path], and returns once it's
     * recording. The platform keeps to the limits in [options], ending the recording there as
     * [PlatformRecording.stop] does.
     *
     * Cancelling the caller gives the recording up, before or after it starts, and the platform
     * then deletes whatever it wrote to [path].
     *
     * @throws CaptureException where the camera can't start it.
     */
    suspend fun startRecording(path: String, options: RecordingOptions): PlatformRecording

    /**
     * Starts a recording as [startRecording] does, taken as [mode] says: at its steady frame rate,
     * or in slow motion, played back at [SLOW_MOTION_PLAYBACK_RATE] frames a second and without
     * sound, and in its dynamic range. A platform whose camera already records as its controls
     * were set takes [startRecording]'s.
     */
    suspend fun startRecording(
        path: String,
        options: RecordingOptions,
        mode: VideoMode,
    ): PlatformRecording = startRecording(path, options)

    /**
     * Writes [picture], a panorama the session stitched from this camera's frames, stored
     * upright, as a JPEG into a new file at [path], tagged as this camera's pictures are: taken
     * now, by this camera, at the place [location] says.
     *
     * @throws CaptureException where it can't be written, or [CaptureFailure.NotImplemented] on a
     *  platform that writes none.
     */
    suspend fun writePanorama(picture: ArgbPicture, path: String, location: CaptureLocation): Unit =
        throw CaptureException(CaptureFailure.NotImplemented)

    /**
     * The angle of view across the longer side of the frames the camera hands over for analysis,
     * in degrees, as its zoom stands now; or null where the platform doesn't know it.
     */
    suspend fun frameFieldOfView(): Float? = null
}

/** A picture of a burst, written into its file. */
internal class BurstPicture(
    /** The file it was written to. */
    val path: String,
    /** How to turn it upright. */
    val orientation: MediaOrientation,
)

/**
 * A recording a platform started. Its file is complete once [finished] returns, however the
 * recording ended: [stop], a limit, or the camera closing, which ends it as [stop] does. Its
 * methods may be called from any thread.
 */
internal interface PlatformRecording {
    /**
     * Pauses the recording, returning once it's paused. The session calls it only where the
     * camera's [CameraCapabilities.pause] is supported.
     *
     * @throws CaptureException where the camera won't pause it after all.
     */
    suspend fun pause()

    /** Resumes the paused recording into the same file, returning once it records again. */
    suspend fun resume()

    /** Asks the recording to end. Asking again, or once it has ended, does nothing. */
    fun stop()

    /**
     * Waits for the recording to end and its file to be complete, and returns how to turn the
     * video upright.
     *
     * Cancelling the caller gives the recording up: the platform stops it and deletes what it
     * wrote.
     *
     * @throws CaptureException where nothing usable was recorded.
     */
    suspend fun finished(): MediaOrientation
}
