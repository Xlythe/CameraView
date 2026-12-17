package com.xlythe.camera.compose

internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? = null

internal actual fun platformBarcodeAvailability(): Capability<Unit> = Capability.NotImplemented

internal actual fun platformTextEngine(script: TextScript): TextEngine? = null

internal actual fun platformTextAvailability(script: TextScript): Capability<Unit> =
    Capability.NotImplemented

/** The shared page finder, which needs nothing of the platform. */
internal actual fun platformDocumentEngine(): DocumentEngine? = PageFinder()

internal actual fun platformDocumentAvailability(): Capability<Unit> = Capability.Supported(Unit)
