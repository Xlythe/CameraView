package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntSize
import kotlin.time.Duration

/** Where a [MediaViewer]'s media is: opening, shown, at the end of a video, or failed. */
public sealed interface PlaybackStatus {
    /** It's being opened, and nothing shows yet. */
    public data object Loading : PlaybackStatus

    /** It shows: a picture, or a video, playing or paused. */
    public data object Ready : PlaybackStatus

    /**
     * A video reached its end and stopped there, on its last frame. [PlaybackState.play] starts
     * it again from the beginning.
     */
    public data object Ended : PlaybackStatus

    /** It can't be shown, for [failure]: a corrupt file is an [MediaFailure.IoError]. */
    public data class Failed(
        /** Why. */
        public val failure: MediaFailure,
    ) : PlaybackStatus
}

/**
 * Plays the video a [MediaViewer] shows, and says where it is. Its properties are Compose state,
 * so what reads them shows them as they change. Commands may come before the viewer has opened
 * the video: they apply once it has.
 *
 * A picture has no playback: it reads as never playing, with no duration, and the commands do
 * nothing.
 *
 * @param playing Whether the video plays as soon as it's open, or waits on its first frame for
 *  [play].
 * @param looping See [looping].
 * @param volume See [volume].
 */
@Stable
public class PlaybackState(
    playing: Boolean = true,
    looping: Boolean = false,
    volume: Float = 1f,
) {
    /** Whether a video was asked to play: true from [play] until [pause] or its end. */
    private var playRequested by mutableStateOf(playing)

    /** Whether the media shown is a video, which only plays. */
    private var showsVideo by mutableStateOf(false)

    /** The video being shown, once it's open, or null. Read and written on the main thread. */
    private var player: VideoPlayer? = null

    /** Where to go once the video is open, asked for before it was, or null. */
    private var pendingSeek: Duration? = null

    /** The size of the upright video in pixels, once it's open, or null. */
    internal var videoSize: IntSize? by mutableStateOf(null)
        private set

    /** Where the media is. */
    public var status: PlaybackStatus by mutableStateOf(PlaybackStatus.Loading)
        private set

    /** Whether the video is playing, or is to play once it's open. Always false for a picture. */
    public val isPlaying: Boolean
        get() = playRequested && showsVideo &&
            (status == PlaybackStatus.Loading || status == PlaybackStatus.Ready)

    /** How far into the video it is, updated each frame while it plays. Zero for a picture. */
    public var position: Duration by mutableStateOf(Duration.ZERO)
        private set

    /** How long the video runs, once it's open; null until then, and for a picture. */
    public var duration: Duration? by mutableStateOf(null)
        private set

    /** What [looping] reads. */
    private var loopingState by mutableStateOf(looping)

    /** What [volume] reads. */
    private var volumeState by mutableStateOf(volume.coerceIn(0f, 1f))

    /** Whether the video starts again from the beginning at its end, rather than stopping. */
    public var looping: Boolean
        get() = loopingState
        set(value) {
            loopingState = value
            player?.looping = value
        }

    /** How loud the video plays, from 0, silent, to 1, as recorded; set outside it, it's clamped. */
    public var volume: Float
        get() = volumeState
        set(value) {
            volumeState = value.coerceIn(0f, 1f)
            player?.volume = volumeState
        }

    /** Plays the video from where it is, or from the beginning once it has ended. */
    public fun play() {
        if (status is PlaybackStatus.Failed) return
        val open = player
        if (status == PlaybackStatus.Ended) {
            status = PlaybackStatus.Ready
            position = Duration.ZERO
            open?.seekTo(Duration.ZERO)
        }
        playRequested = true
        open?.play()
    }

    /** Pauses the video where it is, showing that frame. */
    public fun pause() {
        playRequested = false
        player?.pause()
    }

    /**
     * Shows the video at [position], clamped to its length, and plays on from there if it's
     * playing. A video that had ended is paused there.
     */
    public fun seekTo(position: Duration) {
        if (!showsVideo && status !is PlaybackStatus.Loading) return
        val clamped = duration?.let { position.coerceIn(Duration.ZERO, it) }
            ?: position.coerceAtLeast(Duration.ZERO)
        if (status == PlaybackStatus.Ended) status = PlaybackStatus.Ready
        this.position = clamped
        val open = player
        if (open == null) pendingSeek = clamped else open.seekTo(clamped)
    }

    /**
     * Starts over for new media: a video, or a picture. Called by the viewer showing it. A seek
     * asked for before it opened still applies once it has.
     */
    internal fun reset(video: Boolean) {
        showsVideo = video
        status = PlaybackStatus.Loading
        if (!video) pendingSeek = null
        position = pendingSeek ?: Duration.ZERO
        duration = null
        videoSize = null
    }

    /** Says the picture shows. */
    internal fun pictureShown() {
        status = PlaybackStatus.Ready
    }

    /** Says the media can't be shown, for [failure]. */
    internal fun failed(failure: MediaFailure) {
        status = PlaybackStatus.Failed(failure)
    }

    /** Takes [opened] as the video to play, now that it exists, and hands it what was asked. */
    internal fun bind(opened: VideoPlayer) {
        player = opened
        opened.looping = looping
        opened.volume = volume
    }

    /** Lets [closed] go, as it's being closed. */
    internal fun unbind(closed: VideoPlayer) {
        if (player === closed) player = null
    }

    /** Applies what the video says of itself, on the main thread. */
    internal fun apply(event: VideoEvent) {
        val open = player ?: return
        when (event) {
            is VideoEvent.Ready -> {
                if (status !is PlaybackStatus.Loading) return
                duration = event.duration
                videoSize = event.size
                status = PlaybackStatus.Ready
                pendingSeek?.let {
                    pendingSeek = null
                    val clamped = it.coerceAtMost(event.duration)
                    position = clamped
                    open.seekTo(clamped)
                }
                if (playRequested) open.play()
            }
            is VideoEvent.Playing -> if (status == PlaybackStatus.Ready) playRequested = event.playing
            VideoEvent.Ended -> if (status == PlaybackStatus.Ready) {
                playRequested = false
                position = duration ?: position
                status = PlaybackStatus.Ended
            }
            is VideoEvent.Failed -> status = PlaybackStatus.Failed(event.failure)
        }
    }

    /** Reads how far the video has played, while it plays. */
    internal fun follow(open: VideoPlayer) {
        if (player === open && isPlaying && status == PlaybackStatus.Ready) {
            val at = open.position
            position = duration?.let { at.coerceIn(Duration.ZERO, it) } ?: at
        }
    }
}

/**
 * A [PlaybackState] that lasts as long as this call stays in the composition, for a
 * [MediaViewer] to play and the app's controls to read and command.
 *
 * @param playing Whether a video plays as soon as it's open.
 * @param looping Whether a video starts again at its end.
 * @param volume How loud a video plays, from 0 to 1.
 */
@Composable
public fun rememberPlaybackState(
    playing: Boolean = true,
    looping: Boolean = false,
    volume: Float = 1f,
): PlaybackState = remember { PlaybackState(playing, looping, volume) }
