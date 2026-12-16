package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A panorama being taken, from [CameraSession.startPanorama]. The user turns the camera on the
 * spot, one way, and the camera's frames are stitched as they come. It runs until [finish], which
 * keeps what the turn has covered, however little, or until it's as wide as a panorama is kept,
 * a whole turn at most, where it finishes by itself. [cancel], and the camera closing or being
 * interrupted, end it and keep nothing. Whichever comes first, [await] says how it ended, once
 * and the same way to every caller.
 *
 * Its methods may be called from any thread.
 */
public class Panorama internal constructor(
    /** Where the commands go. */
    private val control: PanoramaControl,
) {
    /**
     * How far the turn has come and how it's going, updated as each frame is stitched, for a
     * guide over the viewfinder.
     */
    public val progress: StateFlow<PanoramaProgress>
        get() = control.progress

    /**
     * Ends the turn and returns the panorama once its file is written: a JPEG of what the turn
     * covered, as wide as it came, upright as the viewfinder showed it. A turn that never got
     * going keeps the first frame. Called again, or once it has ended by itself, it returns the
     * same picture.
     *
     * @throws CaptureException where the panorama failed or was cancelled.
     */
    public suspend fun finish(): Media = control.finish()

    /**
     * Ends the panorama and keeps nothing, so [await] throws [CaptureFailure.Cancelled]. Does
     * nothing once it has ended.
     */
    public fun cancel(): Unit = control.cancel()

    /**
     * Waits for the panorama to end, however it does, and returns it.
     *
     * @throws CaptureException where the panorama failed or was cancelled.
     */
    public suspend fun await(): Media = control.await()
}

/** How far a [Panorama] has come, as of the newest frame. */
@ConsistentCopyVisibility
public data class PanoramaProgress internal constructor(
    /**
     * How far the turn has come towards the widest panorama the camera keeps, from 0 as it
     * starts to 1, where it finishes by itself: a whole turn, or as wide as a picture is kept. It
     * never goes back, as a turn back covers nothing new.
     */
    public val sweep: Float,
    /**
     * Whether the camera turns too fast for its frames to be followed or kept sharp: they're left
     * out until it slows down, and the user should turn more slowly.
     */
    public val tooFast: Boolean,
    /**
     * Whether the camera has drifted off the line it started on, up or down from a turn left or
     * right: the panorama loses what the drift leaves out, and further off, frames are left out
     * until the camera comes back to it.
     */
    public val offLine: Boolean,
)

/**
 * What a [Panorama] does: it holds the progress the stitcher reports, asks the session's
 * coroutine that runs the panorama to end the turn, and holds how the panorama ended.
 */
internal class PanoramaControl {
    /** Written as each frame is stitched. */
    private val mutableProgress = MutableStateFlow(PanoramaProgress(0f, tooFast = false, offLine = false))

    /** See [Panorama.progress]. */
    val progress: StateFlow<PanoramaProgress> = mutableProgress.asStateFlow()

    /** Completes once the turn is to end and be stitched. */
    val ending = CompletableDeferred<Unit>()

    /** Completes once the frames go to the stitcher, or fails with why they never will. */
    private val start = CompletableDeferred<Unit>()

    /** How the panorama ended: the picture, or why there's none. */
    private val result = CompletableDeferred<Media>()

    /** The coroutine the panorama runs in, which [cancel] cancels. Set before [started]. */
    var job: Job? = null

    /** Publishes how far the turn has come. From the stitcher's thread. */
    fun report(progress: PanoramaProgress) {
        mutableProgress.value = progress
    }

    /** Records that the frames go to the stitcher. */
    fun started() {
        start.complete(Unit)
    }

    /** Waits for the frames to go to the stitcher, or throws why they never will. */
    suspend fun awaitStarted() {
        start.await()
    }

    /** Asks for the turn to end and what it covered to be kept. From any thread. */
    fun end() {
        ending.complete(Unit)
    }

    /** See [Panorama.finish]. */
    suspend fun finish(): Media {
        end()
        return await()
    }

    /** See [Panorama.cancel]. */
    fun cancel() {
        job?.cancel()
    }

    /** See [Panorama.await]. */
    suspend fun await(): Media = result.await()

    /** Records how the panorama ended, with the picture or why there's none. */
    fun finishWith(outcome: Result<Media>) {
        outcome.onSuccess { result.complete(it) }.onFailure {
            start.completeExceptionally(it)
            result.completeExceptionally(it)
        }
    }
}

/** The most lines a panorama keeps across its turn at this quality, or null for the frames' own. */
internal val CaptureQuality.panoramaLines: Int?
    get() = when (this) {
        CaptureQuality.LOW -> 480
        CaptureQuality.MEDIUM -> 720
        CaptureQuality.HIGH -> 1080
        CaptureQuality.MAX -> null
    }

/**
 * The longest side of the frames a panorama asks for at this quality, which gives a 16:9 frame
 * held either way at least the lines, or null for the preview's own.
 */
internal val CaptureQuality.panoramaFrameSide: Int?
    get() = when (this) {
        CaptureQuality.LOW -> 854
        CaptureQuality.MEDIUM -> 1280
        CaptureQuality.HIGH -> 1920
        CaptureQuality.MAX -> null
    }
