package com.xlythe.camera.compose.web

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.VideoEvent
import com.xlythe.camera.compose.VideoPlayer
import com.xlythe.camera.compose.platformFileSystem
import kotlinx.browser.document
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import org.w3c.dom.HTMLElement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A video the browser plays, from a copy of the file in the page's files handed to its own
 * video element, which shows over the space the viewer gives it.
 */
internal class WebVideoPlayer(
    /** The file to play. */
    path: String,
    /** Where the video says what it is. */
    private val events: (VideoEvent) -> Unit,
) : VideoPlayer {
    /** The object URL the video element reads the file from. */
    private val url: String? = try {
        fileUrl(path)
    } catch (e: Exception) {
        null
    }

    /** Whether it's been closed. */
    private var closed = false

    /** The video element. */
    private val video: VideoJs? = url?.let {
        playerOf(
            it,
            ready = { millis, width, height ->
                if (!closed) events(VideoEvent.Ready(millis.milliseconds, IntSize(width, height)))
            },
            ended = { if (!closed) events(VideoEvent.Ended) },
            failed = { if (!closed) events(VideoEvent.Failed(MediaFailure.IoError)) },
            playing = { playing -> if (!closed) events(VideoEvent.Playing(playing)) },
        )
    }

    init {
        if (video == null) events(VideoEvent.Failed(MediaFailure.NotFound))
    }

    override fun play() {
        video?.let { playVideo(it, true) }
    }

    override fun pause() {
        video?.let { playVideo(it, false) }
    }

    override fun seekTo(position: Duration) {
        video?.let { seekVideo(it, position.inWholeMicroseconds / 1000.0) }
    }

    override val position: Duration
        get() = video?.let { videoPosition(it).milliseconds } ?: Duration.ZERO

    override var looping: Boolean = false
        set(value) {
            field = value
            video?.let { loopVideo(it, value) }
        }

    override var volume: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            video?.let { videoVolume(it, field.toDouble()) }
        }

    @Composable
    override fun Content(placement: IntRect?, modifier: Modifier) {
        val shown = video ?: return
        Underlay(
            factory = {
                (document.createElement("div") as HTMLElement).apply {
                    style.setProperty("position", "relative")
                    style.setProperty("overflow", "hidden")
                    style.setProperty("pointer-events", "none")
                    appendChild(shown.unsafeCast<HTMLElement>())
                }
            },
            modifier = modifier,
            update = {
                val scale = 1.0 / devicePixelRatio()
                if (placement == null) {
                    placePlayer(shown, 0.0, 0.0, 1.0, 1.0, shown = false)
                } else {
                    placePlayer(
                        shown, placement.left * scale, placement.top * scale,
                        placement.width * scale, placement.height * scale, shown = true)
                }
            },
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        video?.let(::releaseVideo)
        url?.let(::revokeUrl)
    }
}

/** An object URL for a copy of the file at [path] in the page's files, which [revokeUrl] lets go. */
internal fun fileUrl(path: String): String {
    val parts = newParts()
    platformFileSystem.source(path.toPath()).buffer().use { source ->
        val chunk = ByteArray(1 shl 20)
        while (true) {
            val read = source.read(chunk, 0, chunk.size)
            if (read < 0) break
            addPart(parts, chunk.toBytesJs(0, read))
        }
    }
    return blobUrl(parts, "")
}

/** Runs [block] with an object URL for the file at [path], let go after. */
internal suspend fun <T> withFileUrl(path: String, block: suspend (String) -> T): T {
    val url = fileUrl(path)
    try {
        return block(url)
    } finally {
        revokeUrl(url)
    }
}
