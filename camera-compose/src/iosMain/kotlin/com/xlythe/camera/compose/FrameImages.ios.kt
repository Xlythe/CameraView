package com.xlythe.camera.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/** The BGRA picture as a Skia bitmap of its own, which Skia's BGRA takes as it is. */
internal actual fun bgraImageBitmap(bgra: ByteArray, width: Int, height: Int): ImageBitmap {
    val bitmap = Bitmap()
    bitmap.allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
    bitmap.installPixels(bgra)
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}
