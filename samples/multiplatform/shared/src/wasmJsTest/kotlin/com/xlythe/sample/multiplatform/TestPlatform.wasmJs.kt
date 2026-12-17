package com.xlythe.sample.multiplatform

import androidx.compose.ui.graphics.ImageBitmap

/** Saves nothing: a page has no folder to save a screenshot in. */
internal actual fun saveScreen(image: ImageBitmap, name: String) = Unit

/** The browser plays a video in an HTML element, which a test's composition doesn't draw. */
internal actual val showsVideoInTests: Boolean = false
