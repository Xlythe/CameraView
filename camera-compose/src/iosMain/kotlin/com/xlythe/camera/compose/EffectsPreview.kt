@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import platform.AVFoundation.AVLayerVideoGravityResize
import platform.AVFoundation.AVQueuedSampleBufferRenderingStatusFailed
import platform.AVFoundation.AVSampleBufferDisplayLayer
import platform.AVFoundation.enqueueSampleBuffer
import platform.AVFoundation.flush
import platform.AVFoundation.status
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreMedia.CMFormatDescriptionRefVar
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferGetSampleAttachmentsArray
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreMedia.kCMSampleAttachmentKey_DisplayImmediately
import platform.CoreMedia.kCMTimeFlags_Valid
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.Foundation.NSLock
import kotlin.concurrent.AtomicInt

/**
 * The preview while a look or overlays are drawn: the camera's frames from [frames], graded by
 * Core Image, turned and mirrored as the preview shows them, overlaid, and shown by an
 * AVSampleBufferDisplayLayer laid over AVFoundation's preview layer, which still follows the
 * display and maps points beneath it. AVFoundation's layer can't draw them itself, as layers take
 * no filters on iOS.
 *
 * Frames come one at a time on the output's own queue: one that comes while the last is still
 * being drawn is dropped, so a slow one never holds up the camera.
 */
internal class EffectsPreview(
    /** Where the camera's frames come out. */
    private val frames: EffectFrames,
    /** Whether the camera faces the user, whose preview is mirrored. */
    private val front: Boolean,
    /** The interface's orientation, which the frames turn with as the preview's do. */
    private val orientation: InterfaceOrientation,
    /** The main thread, where the layer lives. */
    private val main: SerialQueue,
    /**
     * The part of the frame the viewfinder shows, in fractions of the frame as the preview shows
     * it, turned and mirrored, or null for all of it. Any thread.
     */
    private val visible: () -> Rect?,
) : FrameListener {
    /** Guards [effects], [pool], [following] and [lastShown]. */
    private val lock = NSLock()

    /** The effects drawn now, or null while none are. */
    private var effects: CoreImageEffects? = null

    /** Where the frames are drawn while effects are, or null while none are. */
    private var pool: PixelPool? = null

    /** Keeps [orientation] up to date while frames come. */
    private var following: AutoCloseable? = null

    /** The frame shown last, retained, which a viewfinder's test reads back. */
    private var lastShown: CVPixelBufferRef? = null

    /**
     * 1 while a drawn frame is waiting on [main] to be enqueued onto [layer], so a momentarily
     * busy main thread drops incoming frames instead of piling up IOSurface-backed pixel buffers.
     */
    private val enqueuing = AtomicInt(0)

    /** The layer that shows the graded frames, stretched over its bounds. Main thread only. */
    val layer: AVSampleBufferDisplayLayer by lazy {
        AVSampleBufferDisplayLayer().apply { videoGravity = AVLayerVideoGravityResize }
    }

    /**
     * Draws [effects] from the next frame on, starting the frames where none came, or stops them
     * for null. Says whether frames come. Any thread.
     */
    fun set(effects: CoreImageEffects?): Boolean {
        val wasOn = locked {
            val on = this.effects != null
            this.effects = effects
            on
        }
        if (effects == null) {
            if (wasOn) stop()
            return false
        }
        if (wasOn) return true
        locked {
            following = orientation.follow()
            pool = PixelPool()
        }
        if (frames.startEffects(this)) return true
        stop()
        return false
    }

    /** Stops the frames and lets go of the last one. Any thread. */
    fun stop() {
        frames.stopEffects()
        locked {
            effects = null
            pool?.close()
            pool = null
            following?.close()
            following = null
            lastShown?.let { CVPixelBufferRelease(it) }
            lastShown = null
        }
        main.async { layer.flush() }
    }

    /** The frame shown last, retained for the caller to release, or null before the first. */
    fun shownFrame(): CVPixelBufferRef? = locked { lastShown?.also { CVPixelBufferRetain(it) } }

    override fun onFrame(
        pixels: CVPixelBufferRef,
        timestampNanos: Long,
        turnedTo: CaptureOrientation?,
        details: FrameDetails,
    ) {
        if (!enqueuing.compareAndSet(0, 1)) return
        var handoffToMain = false
        try {
            val (effects, pool) = locked { effects to pool }
            if (effects == null || pool == null) return
            val (turn, mirror) = if (turnedTo == null) {
                iosFrameTurn(orientation.value, front) to front
            } else {
                iosTurnedFrameTurn(orientation.value, turnedTo, front)
            }
            // The background's segmenter reads the frames the preview shows, upright.
            CoreImageEffects.offerToMattes(effects, pixels, turn, timestampNanos)
            val shown = effects.drawnShown(pixels, turn, mirror, visible(), pool) ?: return
            val kept = locked {
                // Not where the effects stopped while the frame was drawn: their stop has let go.
                if (this.pool !== pool) return@locked false
                lastShown?.let { CVPixelBufferRelease(it) }
                lastShown = shown
                true
            }
            if (!kept) {
                CVPixelBufferRelease(shown)
                return
            }
            val sample = displayed(shown, timestampNanos) ?: return
            handoffToMain = true
            main.async {
                try {
                    // A layer the system stopped, as it does in the background, takes frames again
                    // once flushed.
                    if (layer.status == AVQueuedSampleBufferRenderingStatusFailed) layer.flush()
                    layer.enqueueSampleBuffer(sample)
                } finally {
                    CFRelease(sample)
                    enqueuing.value = 0
                }
            }
        } finally {
            if (!handoffToMain) enqueuing.value = 0
        }
    }

    /** [pixels] as a sample buffer stamped [timestampNanos], to show as soon as it's enqueued. */
    private fun displayed(pixels: CVPixelBufferRef, timestampNanos: Long): CMSampleBufferRef? = memScoped {
        val format = alloc<CMFormatDescriptionRefVar>()
        if (CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, pixels, format.ptr) != 0) {
            return null
        }
        val timing = alloc<CMSampleTimingInfo>()
        timing.duration.flags = 0u
        timing.decodeTimeStamp.flags = 0u
        timing.presentationTimeStamp.value = timestampNanos
        timing.presentationTimeStamp.timescale = SampleBuffer.NANOS
        timing.presentationTimeStamp.flags = kCMTimeFlags_Valid
        timing.presentationTimeStamp.epoch = 0
        val sample = alloc<CMSampleBufferRefVar>()
        val status = CMSampleBufferCreateReadyWithImageBuffer(
            kCFAllocatorDefault, pixels, format.value, timing.ptr, sample.ptr)
        CFRelease(format.value)
        val made = sample.value
        if (status != 0 || made == null) return null
        CMSampleBufferGetSampleAttachmentsArray(made, true)?.let { attachments ->
            CFArrayGetValueAtIndex(attachments, 0)?.let { first ->
                CFDictionarySetValue(first.reinterpret(), kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue)
            }
        }
        made
    }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
