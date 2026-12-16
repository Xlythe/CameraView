@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreMedia.CMFormatDescriptionRefVar
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.posix.memcpy

/**
 * Test cameras whose frames the library makes, as the simulator has no camera for AVFoundation
 * to stream: pictures encoded by Skia, as the app's own pictures are drawn, and recordings by
 * AVFoundation's own writer, as the camera's are.
 */
@Composable
internal actual fun rememberTestCameraProvider(): CameraProvider {
    val provider = remember { SyntheticCameraProvider(IosSyntheticMedia, PhotosLibrary()) }
    DisposableEffect(provider) {
        onDispose { provider.close() }
    }
    return provider
}

/** The test cameras' encoders on iOS. */
internal object IosSyntheticMedia : SyntheticMedia {
    override val pictureFormats: Set<PictureFormat> = setOf(PictureFormat.JPEG, PictureFormat.PNG)

    override val videoType: MimeType = MimeType.QUICKTIME

    override fun encodePicture(
        bgra: ByteArray,
        width: Int,
        height: Int,
        format: PictureFormat,
    ): ByteArray {
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val image = Image.makeRaster(info, bgra, width * 4)
        try {
            val encoded = when (format) {
                PictureFormat.PNG -> image.encodeToData(EncodedImageFormat.PNG)
                else -> image.encodeToData(EncodedImageFormat.JPEG, JPEG_QUALITY)
            }
            return checkNotNull(encoded) { "Skia couldn't encode a $format" }.bytes
        } finally {
            image.close()
        }
    }

    override fun startVideo(
        path: String,
        width: Int,
        height: Int,
        frameRate: Int,
        location: GeoLocation?,
    ): SyntheticVideo {
        val format = MovieFormat(
            width, height, VideoCodec.H264, bitRate = width * height * 4, frameRate = frameRate.toDouble(),
            audio = null, location = location, realTime = false)
        val writer = checkNotNull(AvfMovieWriters.create(path, format)) { "No writer for $path" }
        check(writer.start()) { "The writer didn't start" }
        return object : SyntheticVideo {
            /** The frames' duration, at the frame rate. */
            private val frameNanos = 1_000_000_000L / frameRate

            override fun append(bgra: ByteArray, ptsNanos: Long) {
                SampleBuffer.adopt(bgraSample(bgra, width, height, ptsNanos, frameNanos))
                    .use { writer.appendVideo(it) }
            }

            override suspend fun finish(): Boolean {
                val done = CompletableDeferred<Long?>()
                writer.finish { done.complete(it) }
                return done.await() == null
            }

            override fun abandon() = writer.cancel()
        }
    }

    /** The JPEG quality pictures are written at. */
    private const val JPEG_QUALITY = 95
}

/**
 * A [width] by [height] BGRA frame copied from [bgra], rows of four bytes a pixel, stamped at
 * [ptsNanos] for [durationNanos], as a camera's data output hands one over. The caller releases
 * it.
 */
private fun bgraSample(
    bgra: ByteArray,
    width: Int,
    height: Int,
    ptsNanos: Long,
    durationNanos: Long,
): CMSampleBufferRef = memScoped {
    val pixels = alloc<CVPixelBufferRefVar>()
    check(CVPixelBufferCreate(kCFAllocatorDefault, width.convert(), height.convert(),
        kCVPixelFormatType_32BGRA, null, pixels.ptr) == 0) { "No pixel buffer" }
    val buffer = pixels.value!!
    CVPixelBufferLockBaseAddress(buffer, 0u)
    val base = CVPixelBufferGetBaseAddress(buffer)!!.reinterpret<ByteVar>()
    val stride = CVPixelBufferGetBytesPerRow(buffer).toLong()
    bgra.usePinned { pinned ->
        for (y in 0 until height) {
            memcpy(base + y * stride, pinned.addressOf(y * width * 4), (width * 4).convert())
        }
    }
    CVPixelBufferUnlockBaseAddress(buffer, 0u)
    val description = alloc<CMFormatDescriptionRefVar>()
    check(CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, buffer, description.ptr) == 0)
    val timing = alloc<CMSampleTimingInfo>()
    timing.presentationTimeStamp.value = ptsNanos
    timing.presentationTimeStamp.timescale = NANOS_PER_SECOND
    timing.presentationTimeStamp.flags = VALID
    timing.presentationTimeStamp.epoch = 0
    timing.duration.value = durationNanos
    timing.duration.timescale = NANOS_PER_SECOND
    timing.duration.flags = VALID
    timing.duration.epoch = 0
    timing.decodeTimeStamp.flags = 0u
    val sample = alloc<CMSampleBufferRefVar>()
    check(CMSampleBufferCreateReadyWithImageBuffer(
        kCFAllocatorDefault, buffer, description.value, timing.ptr, sample.ptr) == 0) { "No sample" }
    CFRelease(description.value)
    CVPixelBufferRelease(buffer)
    sample.value!!
}

/** Core Media's timescale for nanoseconds. */
private const val NANOS_PER_SECOND = 1_000_000_000

/** Core Media's kCMTimeFlags_Valid. */
private const val VALID = 1u
