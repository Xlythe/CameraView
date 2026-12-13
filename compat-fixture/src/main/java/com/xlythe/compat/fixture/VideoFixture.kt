// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.Video
import com.xlythe.compose.camera.VideoController
import com.xlythe.compose.camera.rememberVideoController
import com.xlythe.view.camera.VideoStream
import java.io.File

fun videoControllerMembers(value: VideoController) {
    read<Boolean>(value.isPlaying)
    value.seekToFirstFrame()
    value.play()
    value.pause()
}

/** Implements only what [VideoController] leaves abstract, as a test's fake does. */
class FakeVideoController : VideoController {
    override val isPlaying: Boolean = stub()
    override fun seekToFirstFrame() {}
    override fun play() {}
    override fun pause() {}
}

@Composable
fun RememberVideoControllerCall() {
    read<VideoController>(rememberVideoController())
}

@Composable
fun VideoEveryArgument() {
    Video(
        file = stub<File?>(),
        uri = stub<Uri?>(),
        stream = stub<VideoStream?>(),
        controller = stub<VideoController>(),
        modifier = stub<Modifier>(),
        mirror = stub<Boolean>(),
        loop = stub<Boolean>(),
        volume = stub<Float>(),
        onCompletion = stub<() -> Unit>(),
        onPlay = stub<() -> Unit>(),
        onPause = stub<() -> Unit>(),
    )
}

@Composable
fun VideoRequiredArguments() {
    Video()
}

@Composable
fun VideoEveryArgument2() {
    Video(
        modifier = stub<Modifier>(),
        mirror = stub<Boolean>(),
        loop = stub<Boolean>(),
        volume = stub<Float>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        stream = stub<VideoStream?>(),
        controller = stub<MutableState<VideoController?>>(),
        onCompletion = stub<() -> Unit>(),
        onPlay = stub<() -> Unit>(),
        onPause = stub<() -> Unit>(),
    )
}

@Composable
fun VideoRequiredArguments2() {
    Video(
        controller = stub<MutableState<VideoController?>>(),
    )
}
