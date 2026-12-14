package com.xlythe.camera.consumer

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/** [CameraScreen], for the Swift app to show. */
fun MainViewController(): UIViewController = ComposeUIViewController { CameraScreen() }
