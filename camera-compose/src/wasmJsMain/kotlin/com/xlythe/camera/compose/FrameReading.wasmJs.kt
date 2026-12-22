package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.WebBarcodes

/** The page's `BarcodeDetector`, where it has one. */
internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? =
    if (WebBarcodes.available()) WebBarcodes(formats) else null

/** Supported where the page has a `BarcodeDetector`; the app adds one where the browser hasn't. */
internal actual fun platformBarcodeAvailability(): Capability<Unit> =
    if (WebBarcodes.available()) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

internal actual fun platformTextEngine(script: TextScript): TextEngine? = null

internal actual fun platformTextAvailability(script: TextScript): Capability<Unit> =
    Capability.NotImplemented

/** The shared page finder, which needs nothing of the platform. */
internal actual fun platformDocumentEngine(): DocumentEngine? = PageFinder()

internal actual fun platformDocumentAvailability(): Capability<Unit> = Capability.Supported(Unit)
