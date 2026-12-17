package com.xlythe.sample.multiplatform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSProcessInfo
import platform.Foundation.create

/**
 * Saves [image] as ios-test-cameras-[name].png in the folder SAMPLE_SCREENSHOTS names, which
 * -Psample.screenshots sets: the simulator writes to the Mac's own folders.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal actual fun saveScreen(image: ImageBitmap, name: String) {
    val folder = NSProcessInfo.processInfo.environment["SAMPLE_SCREENSHOTS"] as? String ?: return
    val skia = Image.makeFromBitmap(image.asSkiaBitmap())
    val png = skia.encodeToData(EncodedImageFormat.PNG)?.bytes
    skia.close()
    if (png == null) return
    NSFileManager.defaultManager.createDirectoryAtPath(folder, true, null, null)
    val data = png.usePinned { NSData.create(bytes = it.addressOf(0), length = png.size.toULong()) }
    NSFileManager.defaultManager.createFileAtPath("$folder/ios-test-cameras-$name.png", data, null)
}

/** iOS shows a video in a UIKit view, which needs the window a test's composition has none of. */
internal actual val showsVideoInTests: Boolean = false
