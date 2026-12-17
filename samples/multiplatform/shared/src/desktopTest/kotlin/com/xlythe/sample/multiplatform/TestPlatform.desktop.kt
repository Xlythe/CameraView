package com.xlythe.sample.multiplatform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import java.io.File
import javax.imageio.ImageIO

/** Saves [image] as desktop-<os>-test-cameras-[name].png where -Psample.screenshots says. */
internal actual fun saveScreen(image: ImageBitmap, name: String) {
    val folder = System.getProperty("sample.screenshots") ?: return
    val os = System.getProperty("os.name").substringBefore(' ').lowercase()
    val file = File(File(folder).apply { mkdirs() }, "desktop-$os-test-cameras-$name.png")
    ImageIO.write(image.toAwtImage(), "png", file)
}

/** The desktop draws a video's frames in the composition, so they show in a test. */
internal actual val showsVideoInTests: Boolean = true
