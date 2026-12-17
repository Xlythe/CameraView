package com.xlythe.camera.compose

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/** The BGRA picture as an ARGB_8888 bitmap, whose ints are ARGB, as BGRA's bytes read. */
internal actual fun bgraImageBitmap(bgra: ByteArray, width: Int, height: Int): ImageBitmap {
    val colors = IntArray(width * height) { i ->
        val at = i * 4
        (bgra[at + 3].toInt() and 0xff shl 24) or (bgra[at + 2].toInt() and 0xff shl 16) or
            (bgra[at + 1].toInt() and 0xff shl 8) or (bgra[at].toInt() and 0xff)
    }
    return Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}
