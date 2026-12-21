package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.WebPortrait

// The browser's portrait detectors: the desktop's models from OpenCV's model zoo, through the
// onnxruntime-web the page adds. DECISIONS.md says why.

internal actual fun platformFaceEngine(): FaceEngine? = WebPortrait.faces()

internal actual fun platformFaceAvailability(): Capability<Unit> =
    WebPortrait.availability(WebPortrait.FACE_MODEL)

internal actual fun platformHandEngine(maxHands: Int): HandEngine? = WebPortrait.hands(maxHands)

internal actual fun platformHandAvailability(): Capability<Unit> =
    WebPortrait.availability(WebPortrait.PALM_MODEL, WebPortrait.HAND_MODEL)

internal actual fun platformMatteEngine(): MatteEngine? = WebPortrait.matte()

internal actual fun platformMatteAvailability(): Capability<Unit> =
    WebPortrait.availability(WebPortrait.MATTE_MODEL)
