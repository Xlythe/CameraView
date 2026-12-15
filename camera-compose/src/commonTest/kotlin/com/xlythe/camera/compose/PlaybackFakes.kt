package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import okio.FileSystem
import okio.Path
import kotlin.time.Duration

/**
 * A platform's media that decodes and plays nothing: it records what it was asked, hands back
 * [pictures] and [frames] made to order, and opens [FakeVideoPlayer]s the test drives.
 */
internal class FakeMediaPlatform(
    /** Where temporary copies go. */
    temporaryDirectory: Path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY,
) : MediaPlatform {
    /** Copies what isn't a file into [temporaryDirectory]. */
    override val io = MediaIo(temporaryDirectory = temporaryDirectory)

    /** Each picture asked for: its path and the size it was to cover. */
    val pictureRequests = mutableListOf<Pair<String, IntSize>>()

    /** Each frame asked for: its path, the time and the size it was to cover. */
    val frameRequests = mutableListOf<Triple<String, Duration, IntSize>>()

    /** Each video opened, in order. */
    val players = mutableListOf<FakeVideoPlayer>()

    /** Makes the picture for a path and a size, or throws as a decoder would. */
    var pictures: (String, IntSize) -> ImageBitmap = { _, size -> ImageBitmap(size.width, size.height) }

    /** Makes the frame for a path, a time and a size, or throws as a decoder would. */
    var frames: (String, Duration, IntSize) -> ImageBitmap = { _, _, size -> ImageBitmap(size.width, size.height) }

    override suspend fun picture(path: String, mimeType: MimeType, size: IntSize): ImageBitmap {
        pictureRequests += path to size
        return pictures(path, size)
    }

    override suspend fun videoFrame(path: String, position: Duration, size: IntSize): ImageBitmap {
        frameRequests += Triple(path, position, size)
        return frames(path, position, size)
    }

    override fun openVideo(path: String, events: (VideoEvent) -> Unit): VideoPlayer =
        FakeVideoPlayer(path, events).also { players += it }
}

/** A video that plays nothing: it records each command, and says what the test tells it to. */
internal class FakeVideoPlayer(
    /** The file it opened. */
    val path: String,
    /** Hears what it says. */
    private val events: (VideoEvent) -> Unit,
) : VideoPlayer {
    /** Each command, in order, as text: `play`, `pause`, `seek 1.5s`, `looping true`, `volume 0.5`. */
    val commands = mutableListOf<String>()

    /** Each placement it was shown at, in order. */
    val placements = mutableListOf<IntRect?>()

    /** Whether it was closed. */
    var closed = false
        private set

    /** What [position] reads. */
    var at: Duration = Duration.ZERO

    override fun play() {
        commands += "play"
    }

    override fun pause() {
        commands += "pause"
    }

    override fun seekTo(position: Duration) {
        commands += "seek $position"
        at = position
    }

    /** Where it is: [at]. */
    override val position: Duration
        get() = at

    /** Whether it's asked to loop, recorded in [commands]. */
    override var looping: Boolean = false
        set(value) {
            field = value
            commands += "looping $value"
        }

    /** How loud it's asked to play, recorded in [commands]. */
    override var volume: Float = 1f
        set(value) {
            field = value
            commands += "volume $value"
        }

    @Composable
    override fun Content(placement: IntRect?, modifier: Modifier) {
        if (placements.lastOrNull() != placement || placements.isEmpty()) placements += placement
    }

    override fun close() {
        closed = true
    }

    /** Says [event], as the platform's player would. */
    fun say(event: VideoEvent) = events(event)
}
