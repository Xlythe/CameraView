package com.xlythe.camera.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith

/**
 * The reading contract on a device's ML Kit and camera-view's document finder, which read the
 * fixtures' frames as they read a camera's. The test APK carries ML Kit's Latin model.
 */
@RunWith(AndroidJUnit4::class)
class FrameReadingDeviceTest : FrameReadingContract() {
    override val latinTextAvailable: Boolean =
        TextRecognizer.availability(TextScript.LATIN) is Capability.Supported

    override val someScriptIsMissing: Boolean = true

    override val platform: String = "android"

    // ML Kit's box round the fixture's first line starts partway into its first letter, 58
    // pixels of the frame's 960 in from the ink, where every other platform's is within 30.
    override val textTolerance: Float = 0.07f
}
