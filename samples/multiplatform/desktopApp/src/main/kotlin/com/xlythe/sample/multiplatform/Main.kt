package com.xlythe.sample.multiplatform

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

/**
 * The desktop app: the shared screen in a window of its own. `--test-cameras` runs it on the
 * library's test cameras, as on a computer with no camera: `run --args=--test-cameras`.
 */
fun main(args: Array<String>) = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Camera",
        state = rememberWindowState(width = 960.dp, height = 600.dp),
    ) {
        CameraApp(testCameras = "--test-cameras" in args)
    }
}
