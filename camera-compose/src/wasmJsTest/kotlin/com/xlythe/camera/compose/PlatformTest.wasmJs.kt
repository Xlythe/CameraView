package com.xlythe.camera.compose

/** kotlin.test's own runner, in the browser Karma starts. */
actual abstract class PlatformTest actual constructor()

/** Skia draws for real, into the page's WebGL canvas. */
internal actual val composeDrawsPixels: Boolean = true

/** Compose's own. */
internal actual fun clearPicture(width: Int, height: Int): androidx.compose.ui.graphics.ImageBitmap =
    androidx.compose.ui.graphics.ImageBitmap(width, height)
