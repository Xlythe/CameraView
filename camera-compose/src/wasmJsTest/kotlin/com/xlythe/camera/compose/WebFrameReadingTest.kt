package com.xlythe.camera.compose

/**
 * The reading contract in the browser: the page's `BarcodeDetector`, the browser's own where it
 * has one and otherwise the `barcode-detector` polyfill the test page adds; tesseract.js, where the
 * run names Tesseract's language data with -Pcameraview.tessdata, and otherwise held to failing as
 * missing data makes it; both of which read behind the frames; and camera-view's document finder.
 */
class WebFrameReadingTest : FrameReadingContract() {
    override val latinTextAvailable: Boolean = pageHasTesseract()

    override val someScriptIsMissing: Boolean = true

    override val platform: String = "browser-" + browserName()

    override val readsBehind: Boolean = true
}

/** Whether the test page has tesseract.js, which it has where the run names the language data. */
private fun pageHasTesseract(): Boolean = js("typeof globalThis.Tesseract === 'object' && globalThis.Tesseract !== null")

/** The browser's name, and whether its `BarcodeDetector` is its own, for the timings logged. */
private fun browserName(): String = js("""
    (navigator.userAgent.indexOf('Firefox') >= 0 ? 'firefox' : navigator.userAgent.indexOf('Chrome') >= 0 ? 'chrome' : 'webkit') +
        (/\[native code\]/.test(Function.prototype.toString.call(globalThis.BarcodeDetector)) ? '-native' : '-polyfill')
""")
