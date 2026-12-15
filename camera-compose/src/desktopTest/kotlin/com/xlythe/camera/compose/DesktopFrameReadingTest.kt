package com.xlythe.camera.compose

/**
 * The reading contract on the desktop's detectors: ZXing, Tesseract and camera-view's document
 * finder. Text is read where the run names Tesseract's language data with
 * -Pcameraview.tessdata, or the machine has it installed, and otherwise held to failing as a
 * missing model makes it.
 */
class DesktopFrameReadingTest : FrameReadingContract() {
    override val latinTextAvailable: Boolean =
        System.getProperty("com.xlythe.camera.tessdata") != null ||
            TextRecognizer.availability(TextScript.LATIN) is Capability.Supported

    override val someScriptIsMissing: Boolean = true

    override val platform: String = "desktop-" + System.getProperty("os.name")
}
