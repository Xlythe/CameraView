@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.NSNumber

/**
 * A photo pipeline that stands for AVCapturePhotoOutput: it "captures" a [width] x [height]
 * quadrant image as the sensor sees it, tags the EXIF orientation AVFoundation tags for the
 * back camera at the connection's orientation and mirroring, has [capture]'s metadata function
 * make the file's metadata, and encodes it for real with ImageIO. It never fires a flash: it
 * only records what was asked. A Live Photo's movie is a real QuickTime file AVFoundation's
 * writer makes, as a camera's is: [MOVIE_FRAMES] frames of the quadrant image as the sensor sees
 * it, at 30 a second with sound, the still at [MOVIE_STILL_US].
 */
internal class FakePhotoOutput(
    /** Codecs it offers. */
    override val codecs: Set<PhotoCodec> = setOf(PhotoCodec.JPEG, PhotoCodec.HEIF),
    /** Flash modes it offers. */
    override val flashModes: Set<PhotoFlash> = setOf(PhotoFlash.OFF, PhotoFlash.ON, PhotoFlash.AUTO),
    /** The sensor image's width. */
    private val width: Int = 64,
    /** The sensor image's height. */
    private val height: Int = 48,
    /** Where it takes Live Photos. */
    override val livePhotos: LivePhotoSupport = LivePhotoSupport.NOW,
    /**
     * Called with whether the session is in the photo preset, as turning Live Photos on and off
     * moves it where they're taken only there.
     */
    private val onPhotoPreset: (Boolean) -> Unit = {},
) : PhotoOutput {
    /** Whether Live Photos are on. */
    var livePhotosOn = false
        private set

    override fun setLivePhotos(enabled: Boolean, keepPreset: Boolean): Boolean {
        if (enabled == livePhotosOn) return true
        when (livePhotos) {
            LivePhotoSupport.NOW -> Unit
            LivePhotoSupport.PHOTO_PRESET -> if (enabled || !keepPreset) onPhotoPreset(enabled)
            LivePhotoSupport.NOT_IN_FORMAT, LivePhotoSupport.NEVER -> return !enabled
        }
        livePhotosOn = enabled
        return true
    }

    /** The settings of each capture asked for, in order. */
    val requests = mutableListOf<PhotoSettings>()

    /** An AVFoundation error code to fail the next captures with, or null to take them. */
    var failWith: Long? = null

    /** Whether to hold results back until [deliver], as a slow capture does. */
    var hold = false

    /** Results held back. */
    private val held = mutableListOf<() -> Unit>()

    /** Whether [release] was called. */
    var released = false

    override fun capture(
        settings: PhotoSettings,
        metadata: (Map<Any?, Any?>) -> Map<Any?, Any?>,
        done: (PhotoResult) -> Unit,
    ) {
        requests += settings
        val failure = failWith
        val result = if (failure != null) {
            PhotoResult.Failed(failure)
        } else {
            val camera = mapOf<Any?, Any?>(
                PhotoKeys.orientation to NSNumber(int = exifFor(settings.orientation)),
                "{Exif}" to mapOf<Any?, Any?>("LensModel" to "Fake back camera"),
            )
            val written = metadata(camera)
            val image = quadrantImage(width, height)
            val bytes = encodeImage(image, settings.codec, written)
            CGImageRelease(image)
            PhotoResult.Taken(bytes, written)
        }
        val movie = settings.movie?.takeIf { livePhotosOn && result is PhotoResult.Taken }
        if (movie == null) {
            if (hold) held += { done(result) } else done(result)
            return
        }
        val taken = result as PhotoResult.Taken
        // As AVFoundation does, once the movie is written after the still.
        writeMovie(movie) { made ->
            val live = PhotoResult.Taken(taken.bytes, taken.metadata, if (made) LiveMovie(movie, MOVIE_STILL_US) else null)
            if (hold) held += { done(live) } else done(live)
        }
    }

    /** Writes a Live Photo's movie to [path] and calls [done] with whether it was written. */
    private fun writeMovie(path: String, done: (Boolean) -> Unit) {
        val writer = AvfMovieWriters.create(
            path,
            MovieFormat(
                MOVIE_WIDTH, MOVIE_HEIGHT, VideoCodec.H264, bitRate = 500_000, frameRate = 30.0,
                audio = AudioTrackFormat(SOUND_RATE, 1), location = null, realTime = false))
        if (writer == null || !writer.start()) {
            done(false)
            return
        }
        for (index in 0 until MOVIE_FRAMES) {
            val at = index * FRAME_NANOS
            SampleBuffer.adopt(
                syntheticVideoBuffer(MOVIE_WIDTH, MOVIE_HEIGHT, at, FRAME_NANOS) { x, y ->
                    quadrantColour(x, y, MOVIE_WIDTH, MOVIE_HEIGHT)
                },
            ).use { writer.appendVideo(it) }
            SampleBuffer.adopt(syntheticAudioBuffer(ShortArray(SOUND_RATE / 30), SOUND_RATE, 1, at))
                .use { writer.appendAudio(it) }
        }
        writer.finish { error -> done(error == null) }
    }

    /** Delivers the results held back. */
    fun deliver() {
        val pending = held.toList()
        held.clear()
        pending.forEach { it() }
    }

    override fun release() {
        released = true
    }

    companion object {
        /** The frames in a Live Photo's movie: three seconds' worth. */
        const val MOVIE_FRAMES = 90

        /** Where the still is shown in a Live Photo's movie, in microseconds: its middle. */
        const val MOVIE_STILL_US = 1_500_000L

        /** A Live Photo movie's width. */
        const val MOVIE_WIDTH = 160

        /** A Live Photo movie's height. */
        const val MOVIE_HEIGHT = 120

        /** A movie frame's duration, at 30 frames a second. */
        private const val FRAME_NANOS = 1_000_000_000L / 30

        /** The movie's sound's sample rate. */
        private const val SOUND_RATE = 48_000

        /**
         * The EXIF orientation AVFoundation tags a back camera's picture with, the sensor being
         * landscape with the home side to the right, at [orientation].
         */
        fun exifFor(orientation: CaptureOrientation): Int {
            val upright = when (orientation.videoOrientation) {
                // Portrait, upside down, landscape right, landscape left.
                1L -> 6
                2L -> 8
                3L -> 1
                else -> 3
            }
            if (!orientation.mirrored) return upright
            return when (upright) {
                6 -> 5
                8 -> 7
                1 -> 2
                else -> 4
            }
        }
    }
}
