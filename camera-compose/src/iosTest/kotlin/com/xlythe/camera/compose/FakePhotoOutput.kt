@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.NSNumber

/**
 * A photo pipeline that stands for AVCapturePhotoOutput: it "captures" a [width] x [height]
 * quadrant image as the sensor sees it, tags the EXIF orientation AVFoundation tags for the
 * back camera at the connection's orientation and mirroring, has [capture]'s metadata function
 * make the file's metadata, and encodes it for real with ImageIO. It never fires a flash: it
 * only records what was asked.
 */
internal class FakePhotoOutput(
    /** Codecs it offers. */
    override val codecs: Set<PhotoCodec> = setOf(PhotoCodec.JPEG, PhotoCodec.HEIF),
    /** Flash modes it offers. */
    override val flashModes: Set<PhotoFlash> = setOf(PhotoFlash.OFF, PhotoFlash.ON, PhotoFlash.AUTO),
    /** The sensor image's width. */
    private val width: Int = 64,
    /** The sensor image's height. */
    private val height: Int = 48,
) : PhotoOutput {
    /** The settings of each capture asked for, in order. */
    val requests = mutableListOf<PhotoSettings>()

    /** An AVFoundation error code to fail the next captures with, or null to take them. */
    var failWith: Long? = null

    /** Whether to hold results back until [deliver], as a slow capture does. */
    var hold = false

    /** Results held back. */
    private val held = mutableListOf<() -> Unit>()

    /** Whether [release] was called. */
    var released = false

    override fun capture(
        settings: PhotoSettings,
        metadata: (Map<Any?, Any?>) -> Map<Any?, Any?>,
        done: (PhotoResult) -> Unit,
    ) {
        requests += settings
        val failure = failWith
        val result = if (failure != null) {
            PhotoResult.Failed(failure)
        } else {
            val camera = mapOf<Any?, Any?>(
                PhotoKeys.orientation to NSNumber(int = exifFor(settings.orientation)),
                "{Exif}" to mapOf<Any?, Any?>("LensModel" to "Fake back camera"),
            )
            val written = metadata(camera)
            val image = quadrantImage(width, height)
            val bytes = encodeImage(image, settings.codec, written)
            CGImageRelease(image)
            PhotoResult.Taken(bytes, written)
        }
        if (hold) held += { done(result) } else done(result)
    }

    /** Delivers the results held back. */
    fun deliver() {
        val pending = held.toList()
        held.clear()
        pending.forEach { it() }
    }

    override fun release() {
        released = true
    }

    companion object {
        /**
         * The EXIF orientation AVFoundation tags a back camera's picture with, the sensor being
         * landscape with the home side to the right, at [orientation].
         */
        fun exifFor(orientation: CaptureOrientation): Int {
            val upright = when (orientation.videoOrientation) {
                // Portrait, upside down, landscape right, landscape left.
                1L -> 6
                2L -> 8
                3L -> 1
                else -> 3
            }
            if (!orientation.mirrored) return upright
            return when (upright) {
                6 -> 5
                8 -> 7
                1 -> 2
                else -> 4
            }
        }
    }
}
