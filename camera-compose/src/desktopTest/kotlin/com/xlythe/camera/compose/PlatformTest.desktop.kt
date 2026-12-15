package com.xlythe.camera.compose

/** JUnit's default runner. */
actual abstract class PlatformTest actual constructor()

/** Skia draws for real. */
internal actual val composeDrawsPixels: Boolean = true

/** Compose's own. */
internal actual fun clearPicture(width: Int, height: Int): androidx.compose.ui.graphics.ImageBitmap =
    androidx.compose.ui.graphics.ImageBitmap(width, height)
