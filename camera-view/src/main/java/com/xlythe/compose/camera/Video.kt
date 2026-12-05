package com.xlythe.compose.camera

import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xlythe.view.camera.VideoStream
import com.xlythe.view.camera.VideoView
import java.io.File
import java.util.concurrent.TimeUnit

private const val TAG = "Camera"

interface VideoController {
    fun seekToFirstFrame()
    fun play()
    fun pause()

    /**
     * Whether the video is playing, read as state so a composable reading it, such as a
     * play/pause button, recomposes when it changes. The controller [rememberVideoController]
     * makes keeps it while a [Video] shows it; one written before this existed says false.
     */
    val isPlaying: Boolean
        get() = false
}

private class VideoControllerImpl(
    private val viewProvider: () -> VideoView?
) : VideoController {
    private fun getView(): VideoView? {
        return viewProvider()
    }

    override fun seekToFirstFrame() {
        getView()?.seekToFirstFrame()
            ?: Log.e(TAG, "View not available for seekToFirstFrame")
    }

    override fun play() {
        getView()?.play()
            ?: Log.e(TAG, "View not available for play")
    }

    override fun pause() {
        getView()?.pause()
            ?: Log.e(TAG, "View not available for pause")
    }

    override val isPlaying: Boolean
        get() = getView()?.isPlaying ?: false
}

/**
 * Remembers a [VideoController] to hand to [Video] and call from anywhere in the composition. It
 * exists from the first composition, before the video does: a call made while no [Video] shows
 * it is logged and dropped. It is saved, so a rotation or process death brings a file or uri back
 * at the moment it had reached, playing if it was.
 */
@Composable
fun rememberVideoController(): VideoController =
    rememberSaveable(saver = HoistedVideoController.Saver) { HoistedVideoController() }

/**
 * The controller [rememberVideoController] remembers. [Video] binds the controller it makes for
 * its view to this one and keeps [isPlaying] up to date, and hands it back the moment a restored
 * video should resume from.
 */
@Stable
internal class HoistedVideoController : VideoController {
    /** The controller [Video] made for its view, or null while no [Video] shows this one. */
    val bound: MutableState<VideoController?> = mutableStateOf(null)

    /** Whether the video is playing, as its view last said. */
    val playing: MutableState<Boolean> = mutableStateOf(false)

    /**
     * Where a file or uri has reached, in milliseconds, while a [Video] shows this controller,
     * or null for none, as for a stream, which plays live.
     */
    var position: (() -> Long?)? = null

    /**
     * The moment, in milliseconds, a restored video resumes from, and whether it plays on, or
     * null once taken or if nothing was saved.
     */
    var restored: Pair<Long, Boolean>? = null

    override val isPlaying: Boolean
        get() = playing.value

    /** The bound controller, or null with the call logged as dropped. */
    private fun target(call: String): VideoController? =
        bound.value ?: null.also { Log.e(TAG, "No video is showing for $call") }

    override fun seekToFirstFrame() {
        target("seekToFirstFrame")?.seekToFirstFrame()
    }

    override fun play() {
        target("play")?.play()
    }

    override fun pause() {
        target("pause")?.pause()
    }

    companion object {
        /**
         * Saves the moment a file or uri had reached and whether it was playing, read from the
         * view as the state is saved, so a rotation resumes it there. Nothing of a stream's.
         */
        val Saver: Saver<HoistedVideoController, Any> = listSaver(
            save = { controller ->
                val reached = controller.position?.invoke()
                val pending = controller.restored
                when {
                    reached != null -> listOf(reached, controller.playing.value)
                    pending != null -> listOf(pending.first, pending.second)
                    else -> emptyList()
                }
            },
            restore = { saved ->
                HoistedVideoController().apply {
                    if (saved.size == 2) {
                        restored = (saved[0] as Long) to (saved[1] as Boolean)
                        playing.value = saved[1] as Boolean
                    }
                }
            },
        )
    }
}

/**
 * A Composable that plays a video: a file, a uri or a stream.
 *
 * ```
 * val controller = rememberVideoController()
 * Video(uri = uri, controller = controller, modifier = Modifier.fillMaxSize())
 * IconButton(onClick = { if (controller.isPlaying) controller.pause() else controller.play() })
 * ```
 *
 * @param file The file to play.
 * @param uri The uri to play, such as the one [Camera]'s onVideoSaved reports.
 * @param stream The stream to play.
 * @param controller Plays, pauses and seeks, and says whether the video is playing. See
 *  [rememberVideoController], which also brings a file or uri back where it was after a rotation.
 * @param modifier Modifier for layout.
 * @param mirror If the video should be mirrored.
 * @param loop If the video should loop after completing.
 * @param volume The volume from 0.0f to 1.0f.
 * @param onCompletion Called as the video plays to its end.
 * @param onPlay Called as the video starts playing.
 * @param onPause Called as the video pauses.
 */
@Composable
fun Video(
    file: File? = null,
    uri: Uri? = null,
    stream: VideoStream? = null,
    controller: VideoController = rememberVideoController(),
    modifier: Modifier = Modifier,
    mirror: Boolean = false,
    loop: Boolean = false,
    volume: Float = 1f,
    onCompletion: () -> Unit = {},
    onPlay: () -> Unit = {},
    onPause: () -> Unit = {},
) {
    val hoisted = controller as? HoistedVideoController
    // A controller from elsewhere, such as a test's fake, is not bound to anything.
    val unbound = remember { mutableStateOf<VideoController?>(null) }
    VideoImpl(
        modifier = modifier,
        mirror = mirror,
        loop = loop,
        volume = volume,
        file = file,
        uri = uri,
        stream = stream,
        controller = hoisted?.bound ?: unbound,
        hoisted = hoisted,
        onCompletion = onCompletion,
        onPlay = onPlay,
        onPause = onPause,
    )
}

/**
 * A Composable that displays a video.
 *
 * @param modifier Modifier for layout.
 * @param mirror If the video should be mirrored.
 * @param loop If the video should loop after completing.
 * @param volume The volume from 0.0f to 1.0f.
 * @param file The file to play.
 * @param uri The uri to play, such as the one [Camera]'s onVideoSaved reports.
 * @param stream The stream to play.
 * @param controller Exposes the methods {@link CameraController#takePicture(File)},
 *  * {@link CameraController#startRecording(File)} and {@link CameraController#stopRecording()}.
 */
@Deprecated("The controller comes out through MutableState handed in, and nothing is saved. " +
    "Hoist it: Video(controller = rememberVideoController()), which also says isPlaying and " +
    "resumes a file or uri where it was after a rotation.",
    ReplaceWith("Video(file = file, uri = uri, stream = stream, " +
        "controller = rememberVideoController(), modifier = modifier, mirror = mirror, " +
        "loop = loop, volume = volume, onCompletion = onCompletion, onPlay = onPlay, " +
        "onPause = onPause)"))
@Composable
fun Video(
    modifier: Modifier = Modifier,
    mirror: Boolean = false,
    loop: Boolean = false,
    volume: Float = 1f,
    file: File? = null,
    uri: Uri? = null,
    stream: VideoStream? = null,
    controller: MutableState<VideoController?>,
    onCompletion: () -> Unit = {},
    onPlay: () -> Unit = {},
    onPause: () -> Unit = {},
) {
    VideoImpl(
        modifier = modifier,
        mirror = mirror,
        loop = loop,
        volume = volume,
        file = file,
        uri = uri,
        stream = stream,
        controller = controller,
        hoisted = null,
        onCompletion = onCompletion,
        onPlay = onPlay,
        onPause = onPause,
    )
}

@Composable
private fun VideoImpl(
    modifier: Modifier,
    mirror: Boolean,
    loop: Boolean,
    volume: Float,
    file: File?,
    uri: Uri?,
    stream: VideoStream?,
    controller: MutableState<VideoController?>,
    hoisted: HoistedVideoController?,
    onCompletion: () -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
) {
    // Grab system variables
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // The VideoView below is remembered for the life of the composition, so the listeners
    // installed on it capture whichever lambdas the first composition happened to pass. A caller
    // whose callbacks close over state would then keep being called with the stale ones. Track
    // the latest instead, so the listeners read them at the moment they fire.
    val currentOnCompletion by rememberUpdatedState(onCompletion)
    val currentOnPlay by rememberUpdatedState(onPlay)
    val currentOnPause by rememberUpdatedState(onPause)
    val currentHoisted by rememberUpdatedState(hoisted)

    // Initialize and then cache our VideoView.
    val videoView = remember {
        VideoView(context).apply {
            this.setOnCompletionListener {
                currentHoisted?.playing?.value = isPlaying
                currentOnCompletion()
            }

            this.setEventListener(object : VideoView.EventListener {
                override fun onPlay() {
                    currentHoisted?.playing?.value = true
                    currentOnPlay()
                }

                override fun onPause() {
                    currentHoisted?.playing?.value = false
                    currentOnPause()
                }
            })
        }
    }

    // Cache our video controller.
    val videoController = remember(videoView) {
        VideoControllerImpl { videoView }
    }
    DisposableEffect(videoController) {
        controller.value = videoController
        onDispose {}
    }

    // A hoisted controller reads where a file or uri has reached when its state is saved.
    DisposableEffect(hoisted, videoView) {
        hoisted?.position = { videoView.positionMillis() }
        onDispose {
            if (hoisted?.position != null) {
                // Kept as the moment to resume from, should the controller outlive this video.
                videoView.positionMillis()?.let { reached ->
                    hoisted.restored = reached to hoisted.playing.value
                }
                hoisted.position = null
            }
        }
    }

    // Monitor lifecycle states.
    DisposableEffect(lifecycleOwner) {
        onDispose {
            videoView.pause()
            if (controller.value === videoController) {
                controller.value = null
            }
            videoView.setEventListener(null)
            videoView.setOnCompletionListener(null)
        }
    }

    // Wrap our View in a Composable, and then keep it up to date on updates.
    AndroidView(factory = { _ -> videoView }, update = { view ->
        view.setShouldMirror(mirror)
        view.setShouldLoop(loop)
        view.setVolume(volume)
        if (file != null) {
            view.file = file
        }
        if (uri != null) {
            view.setUri(uri)
        }
        if (stream != null) {
            view.stream = stream
        }
        // A restored video goes back to the moment it had reached once it has something to
        // play; the view keeps the moment until the file is ready, and starts it then.
        val resume = hoisted?.restored
        if (resume != null && (file != null || uri != null)) {
            hoisted.restored = null
            view.seekTo(resume.first, TimeUnit.MILLISECONDS)
            if (resume.second) {
                view.play()
            }
        }
    }, modifier = modifier)
}

/**
 * Where a file or uri has reached, in milliseconds, or null for one not yet ready or a stream,
 * which plays live.
 */
private fun VideoView.positionMillis(): Long? {
    if (!isPrepared) {
        return null
    }
    return try {
        mediaPlayer?.currentPosition?.toLong()
    } catch (e: IllegalStateException) {
        null
    }
}
