package com.xlythe.camera.compose

import com.xlythe.camera.compose.desktop.OnnxPortrait

// The desktop's portrait detectors: OpenCV's model zoo through ONNX Runtime, which runs on every
// desktop OS from one jar. DECISIONS.md says why.

internal actual fun platformFaceEngine(): FaceEngine? = OnnxPortrait.faces()

internal actual fun platformFaceAvailability(): Capability<Unit> =
    OnnxPortrait.availability(OnnxPortrait.FACE_MODEL)

internal actual fun platformHandEngine(maxHands: Int): HandEngine? =
    OnnxPortrait.hands(maxHands)

internal actual fun platformHandAvailability(): Capability<Unit> =
    OnnxPortrait.availability(OnnxPortrait.PALM_MODEL, OnnxPortrait.HAND_MODEL)

internal actual fun platformMatteEngine(): MatteEngine? = OnnxPortrait.matte()

internal actual fun platformMatteAvailability(): Capability<Unit> =
    OnnxPortrait.availability(OnnxPortrait.MATTE_MODEL)
