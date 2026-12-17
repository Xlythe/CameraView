package com.xlythe.camera.compose

internal actual fun platformFaceEngine(): FaceEngine? = null

internal actual fun platformFaceAvailability(): Capability<Unit> = Capability.NotImplemented

internal actual fun platformHandEngine(maxHands: Int): HandEngine? = null

internal actual fun platformHandAvailability(): Capability<Unit> = Capability.NotImplemented

internal actual fun platformMatteEngine(): MatteEngine? = null

internal actual fun platformMatteAvailability(): Capability<Unit> = Capability.NotImplemented
