package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

/**
 * Opens test cameras, in place of the platform's, in every [rememberCameraSession] within
 * [content]: a back camera filming colour bars that scroll left and a front camera filming dimmer
 * bars that scroll right, each streaming live, so a viewfinder moves, analysis gets every frame,
 * and pictures and recordings are real files in the platform's own formats that play back. For
 * an app's tests, and for running an app where there's no camera to open, as on a simulator or a
 * build machine.
 *
 * They need no permission, so every permission reads as granted and nothing is asked. They have
 * no microphone, so recordings are silent, and none of the controls a lens has, such as zoom or
 * focus. They last as long as this call stays in the composition, and any still open close as
 * it leaves.
 */
@Composable
public fun TestCameras(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalCameraProvider provides rememberTestCameraProvider(),
        content = content,
    )
}

/**
 * The test cameras of the platform this runs on, through its own pipeline, for as long as the
 * call stays in the composition.
 */
@Composable
internal expect fun rememberTestCameraProvider(): CameraProvider
