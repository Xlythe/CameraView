package com.xlythe.camera.compose

/**
 * The reading contract in the browser: the page's `BarcodeDetector`, the browser's own where it
 * has one and otherwise the `barcode-detector` polyfill the test page adds, which reads behind the
 * frames; and camera-view's document finder.
 */
class WebFrameReadingTest : FrameReadingContract() {
    override val latinTextAvailable: Boolean = false

    override val someScriptIsMissing: Boolean = true

    override val platform: String = "browser-" + browserName()

    override val readsBehind: Boolean = true

    /** Text isn't read in a browser yet, so each script says so. */
    override val missingScript: Capability<Unit> = Capability.NotImplemented
}

/** The browser's name, and whether its `BarcodeDetector` is its own, for the timings logged. */
private fun browserName(): String = js("""
    (navigator.userAgent.indexOf('Firefox') >= 0 ? 'firefox' : navigator.userAgent.indexOf('Chrome') >= 0 ? 'chrome' : 'webkit') +
        (/\[native code\]/.test(Function.prototype.toString.call(globalThis.BarcodeDetector)) ? '-native' : '-polyfill')
""")
