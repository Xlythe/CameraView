package com.xlythe.sample.multiplatform

import androidx.compose.ui.window.ComposeUIViewController
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIViewController

/**
 * The app's one screen, which the iOS app shows full screen. Launched with `-testCameras`, as the
 * simulator has no camera, it runs on the library's test cameras.
 */
fun MainViewController(): UIViewController {
    val testCameras = "-testCameras" in NSProcessInfo.processInfo.arguments
    val checkAr = "-verifyAR" in NSProcessInfo.processInfo.arguments
    return ComposeUIViewController {
        if (checkAr && !testCameras) ArCheck() else CameraApp(testCameras)
    }
}
