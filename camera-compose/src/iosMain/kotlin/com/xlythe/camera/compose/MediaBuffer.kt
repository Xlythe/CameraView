@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.CoreFoundation.CFRangeMake
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreMedia.CMAudioFormatDescriptionGetStreamBasicDescription
import platform.CoreMedia.CMFormatDescriptionRefVar
import platform.CoreMedia.CMSampleBufferCopySampleBufferForRange
import platform.CoreMedia.CMSampleBufferCreateCopyWithNewTiming
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferGetDuration
import platform.CoreMedia.CMSampleBufferGetFormatDescription
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetNumSamples
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreMedia.CMSampleBufferGetSampleTimingInfo
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreMedia.CMVideoFormatDescriptionGetDimensions
import platform.CoreMedia.kCMTimeFlags_Valid
import platform.CoreVideo.CVBufferPropagateAttachments
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.posix.memcpy

/**
 * A frame or a run of sound on its way to a recording: a CMSampleBuffer in an app, and a plain
 * value in the recorder's tests. Closing it lets go of it.
 */
internal interface MediaBuffer : AutoCloseable {
    /** When it was captured, on the capture clock, in nanoseconds. */
    val ptsNanos: Long

    /** How long it lasts, in nanoseconds: 0 where the camera doesn't say. */
    val durationNanos: Long

    /** The sample frames of sound it holds, or 1 for a video frame. */
    val frames: Int

    /** The sound's sample rate, or 0 for a video frame. */
    val sampleRate: Int

    /** A video frame's width in pixels, or 0 for sound. */
    val width: Int

    /** A video frame's height in pixels, or 0 for sound. */
    val height: Int

    /** Another hold on the same buffer, to keep after the caller lets go of this one. */
    fun retain(): MediaBuffer

    /**
     * A new buffer of [count] of its sample frames from [first], stamped [time] ticks of
     * [timescale] a second. Where it's video, it's the frame retimed, cut to [crop] where that
     * isn't null, as a copy of those pixels. Null where Core Media can't make one, or can't cut
     * a frame of its pixel format.
     */
    fun copy(first: Int, count: Int, time: Long, timescale: Int, crop: PixelRect? = null): MediaBuffer?

    /**
     * A video frame, upright, whose [visible] part the viewfinder shows, in fractions of it, or
     * all of it for null, drawn on by [effects] into a buffer from [pool] of its size, format and
     * timing. Null for sound, and where Core Image can't draw it.
     */
    fun drawn(effects: CoreImageEffects, visible: Rect?, pool: PixelPool): MediaBuffer?
}

/** A Core Media sample buffer, held until closed. */
internal class SampleBuffer private constructor(
    /** The buffer, retained. */
    val ref: CMSampleBufferRef,
) : MediaBuffer {
    /** Whether [close] has let go of it. */
    private var closed = false

    override val ptsNanos: Long = nanos(CMSampleBufferGetPresentationTimeStamp(ref))

    override val durationNanos: Long = nanos(CMSampleBufferGetDuration(ref))

    override val frames: Int = CMSampleBufferGetNumSamples(ref).toInt()

    override val sampleRate: Int =
        CMSampleBufferGetFormatDescription(ref)
            ?.let { CMAudioFormatDescriptionGetStreamBasicDescription(it) }
            ?.pointed?.mSampleRate?.toInt() ?: 0

    override val width: Int

    override val height: Int

    init {
        val format = CMSampleBufferGetFormatDescription(ref)
        val video = sampleRate == 0 && format != null
        val size = if (video) CMVideoFormatDescriptionGetDimensions(format) else null
        width = size?.useContents { width } ?: 0
        height = size?.useContents { height } ?: 0
    }

    override fun retain(): MediaBuffer = retain(ref)

    override fun copy(
        first: Int,
        count: Int,
        time: Long,
        timescale: Int,
        crop: PixelRect?,
    ): MediaBuffer? = memScoped {
        if (sampleRate == 0 && crop != null) return cropped(crop, time, timescale)
        val range = alloc<CMSampleBufferRefVar>()
        val source = if (sampleRate > 0 && (first != 0 || count != frames)) {
            if (CMSampleBufferCopySampleBufferForRange(
                    kCFAllocatorDefault, ref, CFRangeMake(first.toLong(), count.toLong()),
                    range.ptr) != 0) {
                return null
            }
            range.value ?: return null
        } else {
            ref
        }
        val timing = alloc<CMSampleTimingInfo>()
        if (sampleRate > 0) {
            // Each sample lasts one tick of the sound's own rate.
            set(timing.duration, 1, sampleRate)
            set(timing.presentationTimeStamp, time, timescale)
        } else {
            if (durationNanos > 0) set(timing.duration, durationNanos, NANOS)
            else timing.duration.flags = 0u
            set(timing.presentationTimeStamp, time, timescale)
        }
        timing.decodeTimeStamp.flags = 0u
        val copy = alloc<CMSampleBufferRefVar>()
        val status = CMSampleBufferCreateCopyWithNewTiming(
            kCFAllocatorDefault, source, 1, timing.ptr, copy.ptr)
        if (source != ref) CFRelease(source)
        if (status != 0) return null
        copy.value?.let { adopt(it) }
    }

    override fun drawn(effects: CoreImageEffects, visible: Rect?, pool: PixelPool): SampleBuffer? = memScoped {
        val source = CMSampleBufferGetImageBuffer(ref) ?: return null
        val pixels = effects.drawnPixels(source, visible, pool) ?: return null
        try {
            val format = alloc<CMFormatDescriptionRefVar>()
            val described =
                CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, pixels, format.ptr)
            if (described != 0) return null
            val timing = alloc<CMSampleTimingInfo>()
            if (CMSampleBufferGetSampleTimingInfo(ref, 0, timing.ptr) != 0) {
                CFRelease(format.value)
                return null
            }
            val sample = alloc<CMSampleBufferRefVar>()
            val status = CMSampleBufferCreateReadyWithImageBuffer(
                kCFAllocatorDefault, pixels, format.value, timing.ptr, sample.ptr)
            CFRelease(format.value)
            if (status != 0) return null
            sample.value?.let { adopt(it) }
        } finally {
            CVPixelBufferRelease(pixels)
        }
    }

    /** The frame's [crop] in a new pixel buffer, stamped [time] ticks of [timescale] a second. */
    private fun cropped(crop: PixelRect, time: Long, timescale: Int): MediaBuffer? = memScoped {
        val source = CMSampleBufferGetImageBuffer(ref) ?: return null
        val pixels = cropPixels(source, crop) ?: return null
        try {
            val format = alloc<CMFormatDescriptionRefVar>()
            val described =
                CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, pixels, format.ptr)
            if (described != 0) return null
            val timing = alloc<CMSampleTimingInfo>()
            if (durationNanos > 0) {
                set(timing.duration, durationNanos, NANOS)
            } else {
                timing.duration.flags = 0u
            }
            set(timing.presentationTimeStamp, time, timescale)
            timing.decodeTimeStamp.flags = 0u
            val sample = alloc<CMSampleBufferRefVar>()
            val status = CMSampleBufferCreateReadyWithImageBuffer(
                kCFAllocatorDefault, pixels, format.value, timing.ptr, sample.ptr)
            CFRelease(format.value)
            if (status != 0) return null
            sample.value?.let { adopt(it) }
        } finally {
            CVPixelBufferRelease(pixels)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        CFRelease(ref)
    }

    companion object {
        /** Nanoseconds in a second, as a Core Media timescale. */
        const val NANOS = 1_000_000_000

        /** [ref], which the caller still owns: retained here until closed. */
        fun retain(ref: CMSampleBufferRef): SampleBuffer {
            CFRetain(ref)
            return SampleBuffer(ref)
        }

        /** [ref], which the caller hands over: released when closed. */
        fun adopt(ref: CMSampleBufferRef): SampleBuffer = SampleBuffer(ref)

        /** [time] in nanoseconds, or 0 where it isn't valid. */
        private fun nanos(time: CValue<CMTime>): Long = time.useContents {
            if (flags and kCMTimeFlags_Valid == 0u || timescale <= 0) {
                0
            } else {
                // In two parts, as a clock's ticks times a billion would overflow.
                value / timescale * 1_000_000_000L + value % timescale * 1_000_000_000L / timescale
            }
        }

        /**
         * A new pixel buffer holding [crop] of [source], with its colour attachments, or null
         * where its pixel format isn't one a camera streams: 4:2:0 in two planes, or BGRA.
         */
        private fun cropPixels(
            source: CVPixelBufferRef,
            crop: PixelRect,
        ): CVPixelBufferRef? = memScoped {
            // Each plane's bytes a sample, and how many of the frame's pixels across and down
            // share one.
            val planes = when (CVPixelBufferGetPixelFormatType(source)) {
                kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                kCVPixelFormatType_420YpCbCr8BiPlanarFullRange -> listOf(1 to 1, 2 to 2)
                kCVPixelFormatType_32BGRA -> listOf(4 to 1)
                else -> return null
            }
            val attributes = CFBridgingRetain(
                mapOf<Any?, Any?>(key(kCVPixelBufferIOSurfacePropertiesKey) to emptyMap<Any?, Any?>()))
            val out = alloc<CVPixelBufferRefVar>()
            val status = CVPixelBufferCreate(
                kCFAllocatorDefault, crop.width.toULong(), crop.height.toULong(),
                CVPixelBufferGetPixelFormatType(source), attributes?.reinterpret(), out.ptr)
            attributes?.let { CFRelease(it) }
            val target = out.value
            if (status != 0 || target == null) return null
            CVPixelBufferLockBaseAddress(source, kCVPixelBufferLock_ReadOnly)
            CVPixelBufferLockBaseAddress(target, 0u)
            val planar = planes.size > 1
            for ((plane, layout) in planes.withIndex()) {
                val (bytesPerSample, subsampling) = layout
                val index = plane.toULong()
                val from = (if (planar) CVPixelBufferGetBaseAddressOfPlane(source, index)
                    else CVPixelBufferGetBaseAddress(source))!!.reinterpret<ByteVar>()
                val to = (if (planar) CVPixelBufferGetBaseAddressOfPlane(target, index)
                    else CVPixelBufferGetBaseAddress(target))!!.reinterpret<ByteVar>()
                val fromStride = (if (planar) CVPixelBufferGetBytesPerRowOfPlane(source, index)
                    else CVPixelBufferGetBytesPerRow(source)).toLong()
                val toStride = (if (planar) CVPixelBufferGetBytesPerRowOfPlane(target, index)
                    else CVPixelBufferGetBytesPerRow(target)).toLong()
                val rowBytes = (crop.width / subsampling * bytesPerSample).toULong()
                val left = (crop.x / subsampling * bytesPerSample).toLong()
                for (row in 0 until crop.height / subsampling) {
                    memcpy(
                        to + row * toStride,
                        from + ((crop.y / subsampling + row) * fromStride + left),
                        rowBytes)
                }
            }
            CVPixelBufferUnlockBaseAddress(target, 0u)
            CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly)
            // Its colour space and matrix, so the encoder reads its colours as the camera meant.
            CVBufferPropagateAttachments(source, target)
            target
        }

        /** [ref], a Core Foundation string constant, as the string it is. */
        private fun key(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String

        /** Sets [time] to [value] ticks of [timescale] a second. */
        private fun set(time: CMTime, value: Long, timescale: Int) {
            time.value = value
            time.timescale = timescale
            time.flags = kCMTimeFlags_Valid
            time.epoch = 0
        }
    }
}
