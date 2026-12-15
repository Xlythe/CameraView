@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsPacked
import platform.CoreAudioTypes.kAudioFormatFlagIsSignedInteger
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.CoreMedia.CMAudioFormatDescriptionCreate
import platform.CoreMedia.CMAudioSampleBufferCreateReadyWithPacketDescriptions
import platform.CoreMedia.CMBlockBufferCreateWithMemoryBlock
import platform.CoreMedia.CMBlockBufferRefVar
import platform.CoreMedia.CMBlockBufferReplaceDataBytes
import platform.CoreMedia.CMFormatDescriptionRefVar
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange

/**
 * A [width] x [height] BGRA video frame filled with [argb], stamped at [ptsNanos] for
 * [durationNanos], as a camera's data output hands one over. The caller releases it.
 */
internal fun syntheticVideoBuffer(
    width: Int,
    height: Int,
    argb: Int,
    ptsNanos: Long,
    durationNanos: Long,
): CMSampleBufferRef = syntheticVideoBuffer(width, height, ptsNanos, durationNanos) { _, _ -> argb }

/**
 * A [width] x [height] BGRA video frame whose pixel (x, y) is [colour]'s 0xRRGGBB, stamped at
 * [ptsNanos] for [durationNanos]. The caller releases it.
 */
internal fun syntheticVideoBuffer(
    width: Int,
    height: Int,
    ptsNanos: Long,
    durationNanos: Long,
    colour: (x: Int, y: Int) -> Int,
): CMSampleBufferRef = memScoped {
    val pixels = alloc<CVPixelBufferRefVar>()
    check(CVPixelBufferCreate(kCFAllocatorDefault, width.convert(), height.convert(),
        kCVPixelFormatType_32BGRA, null, pixels.ptr) == 0) { "No pixel buffer" }
    val buffer = pixels.value!!
    CVPixelBufferLockBaseAddress(buffer, 0u)
    val base = CVPixelBufferGetBaseAddress(buffer)!!.reinterpret<UByteVar>()
    val stride = CVPixelBufferGetBytesPerRow(buffer).toInt()
    for (y in 0 until height) {
        val row = y * stride
        for (x in 0 until width) {
            val argb = colour(x, y)
            val at = row + x * 4
            base[at] = (argb and 0xFF).toUByte()
            base[at + 1] = ((argb shr 8) and 0xFF).toUByte()
            base[at + 2] = ((argb shr 16) and 0xFF).toUByte()
            base[at + 3] = 0xFFu
        }
    }
    CVPixelBufferUnlockBaseAddress(buffer, 0u)
    sampleOf(buffer, ptsNanos, durationNanos)
}

/**
 * A [width] x [height] full-range 4:2:0 frame in two planes, as an iPhone camera streams by
 * default, whose pixel (x, y) is [yuv]'s luma, blue and red difference, the chroma taken at
 * each 2 x 2 block's top left; stamped at [ptsNanos] for [durationNanos]. The caller releases
 * it.
 */
internal fun synthetic420Buffer(
    width: Int,
    height: Int,
    ptsNanos: Long,
    durationNanos: Long,
    yuv: (x: Int, y: Int) -> Triple<Int, Int, Int>,
): CMSampleBufferRef = memScoped {
    val pixels = alloc<CVPixelBufferRefVar>()
    check(CVPixelBufferCreate(kCFAllocatorDefault, width.convert(), height.convert(),
        kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, null, pixels.ptr) == 0) { "No pixel buffer" }
    val buffer = pixels.value!!
    CVPixelBufferLockBaseAddress(buffer, 0u)
    val luma = CVPixelBufferGetBaseAddressOfPlane(buffer, 0u)!!.reinterpret<UByteVar>()
    val lumaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0u).toInt()
    val chroma = CVPixelBufferGetBaseAddressOfPlane(buffer, 1u)!!.reinterpret<UByteVar>()
    val chromaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1u).toInt()
    for (y in 0 until height) for (x in 0 until width) {
        val (l, cb, cr) = yuv(x, y)
        luma[y * lumaStride + x] = l.toUByte()
        if (x % 2 == 0 && y % 2 == 0) {
            chroma[y / 2 * chromaStride + x] = cb.toUByte()
            chroma[y / 2 * chromaStride + x + 1] = cr.toUByte()
        }
    }
    CVPixelBufferUnlockBaseAddress(buffer, 0u)
    sampleOf(buffer, ptsNanos, durationNanos)
}

/** A sample buffer of [buffer], which it releases, stamped at [ptsNanos] for [durationNanos]. */
private fun sampleOf(
    buffer: CVPixelBufferRef,
    ptsNanos: Long,
    durationNanos: Long,
): CMSampleBufferRef = memScoped {
    val format = alloc<CMFormatDescriptionRefVar>()
    check(CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, buffer, format.ptr) == 0)
    val timing = alloc<CMSampleTimingInfo>()
    timing.presentationTimeStamp.value = ptsNanos
    timing.presentationTimeStamp.timescale = 1_000_000_000
    timing.presentationTimeStamp.flags = 1u
    timing.presentationTimeStamp.epoch = 0
    timing.duration.value = durationNanos
    timing.duration.timescale = 1_000_000_000
    timing.duration.flags = 1u
    timing.duration.epoch = 0
    timing.decodeTimeStamp.flags = 0u
    val sample = alloc<CMSampleBufferRefVar>()
    check(CMSampleBufferCreateReadyWithImageBuffer(
        kCFAllocatorDefault, buffer, format.value, timing.ptr, sample.ptr) == 0) { "No sample" }
    CFRelease(format.value)
    CVPixelBufferRelease(buffer)
    sample.value!!
}

/**
 * Interleaved signed 16-bit PCM [samples] at [rate] with [channels], stamped at [ptsNanos], as a
 * microphone's data output hands it over. The caller releases it.
 */
internal fun syntheticAudioBuffer(
    samples: ShortArray,
    rate: Int,
    channels: Int,
    ptsNanos: Long,
): CMSampleBufferRef = memScoped {
    val description = alloc<AudioStreamBasicDescription>().apply {
        mSampleRate = rate.toDouble()
        mFormatID = kAudioFormatLinearPCM
        mFormatFlags = kAudioFormatFlagIsSignedInteger or kAudioFormatFlagIsPacked
        mBytesPerPacket = (2 * channels).convert()
        mFramesPerPacket = 1u
        mBytesPerFrame = (2 * channels).convert()
        mChannelsPerFrame = channels.convert()
        mBitsPerChannel = 16u
    }
    val format = alloc<CMFormatDescriptionRefVar>()
    check(CMAudioFormatDescriptionCreate(kCFAllocatorDefault, description.ptr, 0u, null, 0u, null,
        null, format.ptr) == 0) { "No audio format" }
    val bytes = samples.size * 2
    val block = alloc<CMBlockBufferRefVar>()
    check(CMBlockBufferCreateWithMemoryBlock(kCFAllocatorDefault, null, bytes.convert(),
        kCFAllocatorDefault, null, 0u, bytes.convert(), 0u, block.ptr) == 0) { "No block" }
    samples.usePinned { pinned ->
        check(CMBlockBufferReplaceDataBytes(pinned.addressOf(0), block.value, 0u,
            bytes.convert()) == 0)
    }
    val sample = alloc<CMSampleBufferRefVar>()
    val frames = samples.size / channels
    check(CMAudioSampleBufferCreateReadyWithPacketDescriptions(kCFAllocatorDefault, block.value,
        format.value, frames.convert(), CMTimeMake(ptsNanos, 1_000_000_000), null,
        sample.ptr) == 0) { "No audio sample" }
    CFRelease(block.value)
    CFRelease(format.value)
    sample.value!!
}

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
