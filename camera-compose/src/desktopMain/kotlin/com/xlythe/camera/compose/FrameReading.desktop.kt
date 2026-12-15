package com.xlythe.camera.compose

import com.xlythe.camera.compose.desktop.Tesseract
import com.xlythe.camera.compose.desktop.ZxingBarcodes

// The desktop's detectors: ZXing's barcode readers and Tesseract's recognizer, both in Java's
// reach on every desktop OS, and camera-view's document finder in common code. DECISIONS.md says
// why each.

internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? =
    ZxingBarcodes(formats)

internal actual fun platformTextEngine(script: TextScript): TextEngine? = Tesseract.open(script)

internal actual fun isTextScriptAvailable(script: TextScript): Boolean =
    Tesseract.isAvailable(script)

internal actual fun platformDocumentEngine(): DocumentEngine? = PageFinder()
