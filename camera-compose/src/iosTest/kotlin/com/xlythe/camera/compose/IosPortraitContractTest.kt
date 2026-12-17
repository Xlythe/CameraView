@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.Foundation.NSProcessInfo
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateWithData

/**
 * The portrait contract on iOS, with Vision's detectors, which come with the OS. The simulator
 * runs Vision's portrait requests without their models' engine, so there the contract holds
 * each detector to saying it can't run; on a device, each runs. [VisionReadingTest] reads what
 * Vision gives for the same pictures where its models run.
 */
class IosPortraitContractTest : PortraitContract() {
    override fun blocking(block: suspend CoroutineScope.() -> Unit) = runBlocking(block = block)

    override fun decode(jpeg: ByteArray): Picture {
        val image = jpeg.usePinned { pinned ->
            val data = CFDataCreate(
                kCFAllocatorDefault, pinned.addressOf(0).reinterpret(), jpeg.size.toLong())
            val source = CGImageSourceCreateWithData(data, null)
            val image = CGImageSourceCreateImageAtIndex(source, 0u, null)
            CFRelease(source)
            CFRelease(data)
            checkNotNull(image)
        }
        val width = CGImageGetWidth(image).toInt()
        val height = CGImageGetHeight(image).toInt()
        val argb = IntArray(width * height)
        // Each pixel's bytes blue, green, red, alpha: an ARGB int on a little-endian CPU.
        argb.usePinned { pinned ->
            val space = CGColorSpaceCreateDeviceRGB()
            val context = CGBitmapContextCreate(
                pinned.addressOf(0), width.toULong(), height.toULong(), 8u, (width * 4).toULong(),
                space,
                CGImageAlphaInfo.kCGImageAlphaPremultipliedFirst.value or kCGBitmapByteOrder32Little)
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
            CGContextRelease(context)
            CGColorSpaceRelease(space)
        }
        CGImageRelease(image)
        return Picture(width, height, argb)
    }

    override val faceAvailability: Capability<Unit> = vision

    override val handAvailability: Capability<Unit> = vision

    override val matteAvailability: Capability<Unit> = vision

    /**
     * What Vision's portrait requests can do here: everything on a device, and nothing in the
     * simulator, which runs them without their models' engine.
     */
    private val vision: Capability<Unit>
        get() = if (NSProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] != null) {
            Capability.Unsupported
        } else {
            Capability.Supported(Unit)
        }
}
