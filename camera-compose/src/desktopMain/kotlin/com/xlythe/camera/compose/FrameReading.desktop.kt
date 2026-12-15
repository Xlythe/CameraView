package com.xlythe.camera.compose

import com.xlythe.camera.compose.desktop.Tesseract
import com.xlythe.camera.compose.desktop.ZxingBarcodes

// The desktop's detectors: ZXing's barcode readers and Tesseract's recognizer, both in Java's
// reach on every desktop OS, and camera-view's document finder in common code. DECISIONS.md says
// why each.

internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? =
    ZxingBarcodes(formats)

internal actual fun platformBarcodeAvailability(): Capability<Unit> = Capability.Supported(Unit)

internal actual fun platformTextEngine(script: TextScript): TextEngine? = Tesseract.open(script)

// Without the runtime, natives for this machine, or the script's data, the app can add them.
internal actual fun platformTextAvailability(script: TextScript): Capability<Unit> =
    if (Tesseract.isAvailable(script)) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

internal actual fun platformDocumentEngine(): DocumentEngine? = PageFinder()

internal actual fun platformDocumentAvailability(): Capability<Unit> = Capability.Supported(Unit)
