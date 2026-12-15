package com.xlythe.sample.multiplatform

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/** The app's one screen, which the iOS app shows full screen. */
fun MainViewController(): UIViewController = ComposeUIViewController { CameraApp() }
