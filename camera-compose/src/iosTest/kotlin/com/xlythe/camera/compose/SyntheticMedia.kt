@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.kCGBitmapByteOrder32Little

/**
 * A [width] x [height] image whose quadrants are red, green, blue and white, from the top left
 * clockwise, so a turn or a mirror shows in which colour lands where. The caller releases it.
 */
internal fun quadrantImage(width: Int, height: Int): CGImageRef {
    val space = CGColorSpaceCreateDeviceRGB()
    val context = CGBitmapContextCreate(null, width.convert(), height.convert(), 8u,
        (width * 4).convert(), space,
        CGImageAlphaInfo.kCGImageAlphaPremultipliedFirst.value or kCGBitmapByteOrder32Little)!!
    val base = platform.CoreGraphics.CGBitmapContextGetData(context)!!.reinterpret<UByteVar>()
    for (y in 0 until height) for (x in 0 until width) {
        val argb = quadrantColour(x, y, width, height)
        val at = (y * width + x) * 4
        base[at] = (argb and 0xFF).toUByte()
        base[at + 1] = ((argb shr 8) and 0xFF).toUByte()
        base[at + 2] = ((argb shr 16) and 0xFF).toUByte()
        base[at + 3] = 0xFFu
    }
    val image = CGBitmapContextCreateImage(context)!!
    CGContextRelease(context)
    CGColorSpaceRelease(space)
    return image
}

/** The colour of ([x], [y]) in [quadrantImage]: red, green, blue, white from the top left. */
internal fun quadrantColour(x: Int, y: Int, width: Int, height: Int): Int {
    val right = x >= width / 2
    val bottom = y >= height / 2
    return when {
        !right && !bottom -> 0xFF0000
        right && !bottom -> 0x00FF00
        right && bottom -> 0x0000FF
        else -> 0xFFFFFF
    }
}
