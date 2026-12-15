package com.xlythe.camera.compose

/** Runs a test class under its platform's test runner. */
expect abstract class PlatformTest()

/**
 * Whether what Compose draws in a test can be read back as pixels: on the desktop and iOS, which
 * draw with Skia, and not on the JVM's stand-in for Android, which draws nothing.
 */
internal expect val composeDrawsPixels: Boolean

/** A new, clear picture of a size, made as the platform's test can make one. */
internal expect fun clearPicture(width: Int, height: Int): androidx.compose.ui.graphics.ImageBitmap
