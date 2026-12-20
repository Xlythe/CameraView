package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.WebBarcodes
import com.xlythe.camera.compose.web.WebText

/** The page's `BarcodeDetector`, where it has one. */
internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? =
    if (WebBarcodes.available()) WebBarcodes(formats) else null

/** Supported where the page has a `BarcodeDetector`; the app adds one where the browser hasn't. */
internal actual fun platformBarcodeAvailability(): Capability<Unit> =
    if (WebBarcodes.available()) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

/** tesseract.js, where the page has it and names the script's language data. */
internal actual fun platformTextEngine(script: TextScript): TextEngine? {
    val language = script.tesseractLanguage
    if (!WebText.available(language)) return null
    return WebText(checkNotNull(WebText.folder(language)), language)
}

/** Supported where the page has tesseract.js and names the script's language data. */
internal actual fun platformTextAvailability(script: TextScript): Capability<Unit> =
    if (WebText.available(script.tesseractLanguage)) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

/** The shared page finder, which needs nothing of the platform. */
internal actual fun platformDocumentEngine(): DocumentEngine? = PageFinder()

internal actual fun platformDocumentAvailability(): Capability<Unit> = Capability.Supported(Unit)
