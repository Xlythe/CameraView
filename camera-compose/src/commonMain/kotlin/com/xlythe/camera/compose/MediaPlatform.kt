package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.time.Duration

/**
 * What a platform brings to show media: reading it, decoding pictures and frames, and playing
 * video. Android's is camera-view's video view and the platform's decoders, iOS's AVFoundation
 * and ImageIO, and the desktop's GStreamer.
 */
internal interface MediaPlatform {
    /** Reads media as a file, copying what isn't one, including from the shared library. */
    val io: MediaIo

    /**
     * The picture in the file at [path], of type [mimeType], as its pixels are stored: not turned
     * as its metadata says, which [Media.orientation] does. Scaled down, where it's larger, to
     * no less than covers [size].
     *
     * @throws MediaException where it can't be read or decoded
     */
    suspend fun picture(path: String, mimeType: MimeType, size: IntSize): ImageBitmap

    /**
     * The frame of the video in the file at [path] that shows at [position], upright as the file
     * says, as its player shows it. Scaled down, where it's larger, to no less than covers
     * [size].
     *
     * @throws MediaException where it can't be read or decoded
     */
    suspend fun videoFrame(path: String, position: Duration, size: IntSize): ImageBitmap

    /**
     * Opens the video in the file at [path], on the main thread, to say what it is through
     * [events] once it's ready, from any thread. It shows its first frame and waits to be played.
     */
    fun openVideo(path: String, events: (VideoEvent) -> Unit): VideoPlayer
}

/**
 * A video a platform plays. Its commands come on the main thread; what it says of itself goes
 * through the events it was opened with. [close] stops it and releases everything it holds.
 */
internal interface VideoPlayer : AutoCloseable {
    /** Plays from where it is. */
    fun play()

    /** Pauses where it is. */
    fun pause()

    /** Shows the frame at [position], and plays on from there if it's playing. */
    fun seekTo(position: Duration)

    /** How far it has played, read on the main thread. */
    val position: Duration

    /** Whether it starts again at its end, without saying it ended. */
    var looping: Boolean

    /** How loud it plays, from 0 to 1. */
    var volume: Float

    /**
     * Shows the video's frames at [placement], in pixels of the space [modifier] gives it,
     * cropped to that space. Nothing shows where [placement] is null.
     */
    @Composable
    fun Content(placement: IntRect?, modifier: Modifier)

    /**
     * Closes it, from the main thread, as [close] does: once this returns it says nothing more
     * and holds nothing. A player whose close blocks for long does that part off the main thread.
     */
    suspend fun release() = close()
}

/** What a video says of itself as it plays. */
internal sealed interface VideoEvent {
    /** It's open, showing its first frame: it runs for [duration], and shows [size] upright. */
    data class Ready(
        /** How long it runs. */
        val duration: Duration,
        /** Its upright size in pixels. */
        val size: IntSize,
    ) : VideoEvent

    /** Something other than a command, such as a headset's button, played or paused it. */
    data class Playing(
        /** Whether it's playing now. */
        val playing: Boolean,
    ) : VideoEvent

    /** It reached its end, and stopped on its last frame. */
    data object Ended : VideoEvent

    /** It can't be played, for [failure]. */
    data class Failed(
        /** Why. */
        val failure: MediaFailure,
    ) : VideoEvent
}

/**
 * The platform [MediaViewer] and [MediaThumbnail] show media with in place of this one's, which
 * a test provides as a fake. Static: it's read once per viewer. Null, the default, for the
 * platform's own.
 */
internal val LocalMediaPlatform: ProvidableCompositionLocal<MediaPlatform?> =
    staticCompositionLocalOf { null }

/** The platform's media, for as long as the call stays in the composition. */
@Composable
internal fun rememberMediaPlatform(): MediaPlatform =
    LocalMediaPlatform.current ?: rememberPlatformMedia()

/** This platform's own media, for as long as the call stays in the composition. */
@Composable
internal expect fun rememberPlatformMedia(): MediaPlatform
