@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreMedia.CMClockGetHostTimeClock
import platform.CoreMedia.CMClockGetTime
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
import platform.CoreVideo.kCVReturnSuccess
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_sync
import platform.posix.CLOCK_THREAD_CPUTIME_ID
import platform.posix.clock_gettime_nsec_np
import platform.posix.memcpy
import platform.posix.usleep
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The frame contract on the iOS frame path, from Core Video pixel buffers as AVFoundation hands
 * them over: no camera runs in the simulator, so [SimulatedCamera] stands in for the session's
 * video data output.
 */
internal class IosFrameSourceContractTest : FrameSourceContract() {
    override fun startCamera(): ContractCamera = SimulatedCamera(
        width = 630, height = 470, front = true, orientation = INTERFACE_LANDSCAPE_HOME_RIGHT)

    @Test
    fun framesTurnWithTheInterfaceAsThePreviewDoes() {
        // As Apple's Vision samples orient each camera's unmirrored frames for each orientation.
        val turns = listOf(
            INTERFACE_PORTRAIT to (90 to 90),
            INTERFACE_PORTRAIT_UPSIDE_DOWN to (270 to 270),
            INTERFACE_LANDSCAPE_HOME_RIGHT to (0 to 180),
            INTERFACE_LANDSCAPE_HOME_LEFT to (180 to 0),
        )
        for ((orientation, expected) in turns) {
            assertEquals(expected.first, iosFrameTurn(orientation, front = false), "back, $orientation")
            assertEquals(expected.second, iosFrameTurn(orientation, front = true), "front, $orientation")
        }
    }

    private companion object {
        /** UIInterfaceOrientationPortrait. */
        const val INTERFACE_PORTRAIT = 1L
    }
}

/**
 * A camera as an iOS capture session's video data output streams it: one colour, in the pixel
 * format asked for, in Core Video buffers whose rows are padded to its alignment. A frame that
 * comes while the last is still being handed over is dropped, as `alwaysDiscardsLateVideoFrames`
 * drops it.
 */
internal class SimulatedCamera(
    override val width: Int,
    override val height: Int,
    /** Whether it faces the user. */
    front: Boolean,
    /** The interface's orientation, as UIInterfaceOrientation's raw value. */
    orientation: Long,
    override val framesPerSecond: Int = 30,
) : FrameSourceContract.ContractCamera, FrameOutput {
    override val rotationDegrees = iosFrameTurn(orientation, front)
    override val mirrored = front
    override val colour = Triple(200, 120, 40)

    /** Frames streamed so far. */
    private val count = AtomicInt(0)

    override val streamed: Int
        get() = count.load()

    /** Frames handed over so far. */
    val handed = AtomicInt(0)

    /** Thread time spent handing frames over, analyzers included. */
    val handingNanos = AtomicLong(0)

    /** Who takes the frames, while the output is started. */
    private val listener = AtomicReference<FrameListener?>(null)

    /** The pixel format asked for. */
    private val pixelFormat = AtomicLong(0)

    /** Whether a frame is being handed over now. */
    private val busy = AtomicBoolean(false)

    /** Whether it's closed. */
    private val closed = AtomicBoolean(false)

    /** Whether the camera's thread has stopped. */
    private val finished = AtomicBoolean(false)

    /** Where frames are handed over. */
    private val delivery = dispatch_queue_create("test.frames", null)

    override val source: FrameSource = IosFrames(
        dispatchQueue("test.session"), { this }, { front },
        object : InterfaceOrientation {
            override val value = orientation

            override fun follow() = AutoCloseable {}
        })

    init {
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u)) {
            while (!closed.load()) {
                count.addAndFetch(1)
                val target = listener.load()
                if (target != null && busy.compareAndSet(false, true)) {
                    val pixels = pixelBuffer(pixelFormat.load().toUInt())
                    val timestamp = nowNanos()
                    dispatch_async(delivery) {
                        val began = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID.convert())
                        try {
                            target.onFrame(pixels, timestamp, null, FrameDetails.NONE)
                        } finally {
                            handingNanos.addAndFetch(
                                (clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID.convert()) - began).toLong())
                            handed.addAndFetch(1)
                            CVPixelBufferRelease(pixels)
                            busy.store(false)
                        }
                    }
                }
                usleep((1_000_000 / framesPerSecond).convert())
            }
            finished.store(true)
        }
    }

    override fun start(pixelFormat: UInt, listener: FrameListener): Boolean {
        this.pixelFormat.store(pixelFormat.toLong())
        this.listener.store(listener)
        return true
    }

    override fun stop() {
        listener.store(null)
    }

    override fun nowNanos(): Long = nanosOf(CMClockGetTime(CMClockGetHostTimeClock()))

    override fun close() {
        closed.store(true)
        while (!finished.load()) usleep(1_000u)
        dispatch_sync(delivery) {}
    }

    /** A frame of [colour] in [format], each row's padding filled with junk. */
    private fun pixelBuffer(format: UInt): CVPixelBufferRef = memScoped {
        val out = alloc<CVPixelBufferRefVar>()
        check(CVPixelBufferCreate(
            kCFAllocatorDefault, width.convert(), height.convert(), format, null, out.ptr,
        ) == kCVReturnSuccess)
        val pixels = out.value!!
        CVPixelBufferLockBaseAddress(pixels, 0u)
        try {
            val (r, g, b) = colour
            if (format == kCVPixelFormatType_32BGRA) {
                val row = ByteArray(width * 4) { byteArrayOf(b.toByte(), g.toByte(), r.toByte(), -1)[it % 4] }
                fill(CVPixelBufferGetBaseAddress(pixels)!!.reinterpret(),
                    CVPixelBufferGetBytesPerRow(pixels).toInt(), height, row)
            } else {
                val luma = (0.299 * r + 0.587 * g + 0.114 * b).toInt().toByte()
                val cb = (-0.168736 * r - 0.331264 * g + 0.5 * b + 128).toInt().toByte()
                val cr = (0.5 * r - 0.418688 * g - 0.081312 * b + 128).toInt().toByte()
                fill(CVPixelBufferGetBaseAddressOfPlane(pixels, 0u)!!.reinterpret(),
                    CVPixelBufferGetBytesPerRowOfPlane(pixels, 0u).toInt(), height,
                    ByteArray(width) { luma })
                fill(CVPixelBufferGetBaseAddressOfPlane(pixels, 1u)!!.reinterpret(),
                    CVPixelBufferGetBytesPerRowOfPlane(pixels, 1u).toInt(), (height + 1) / 2,
                    ByteArray((width + 1) / 2 * 2) { if (it % 2 == 0) cb else cr })
            }
        } finally {
            CVPixelBufferUnlockBaseAddress(pixels, 0u)
        }
        pixels
    }

    /** Writes [row] into each of [rows] rows [stride] bytes apart from [base], padding after. */
    private fun fill(base: CPointer<ByteVar>, stride: Int, rows: Int, row: ByteArray) {
        val padded = ByteArray(stride) { if (it < row.size) row[it] else PAD }
        padded.usePinned { pinned ->
            for (y in 0 until rows) memcpy(base + y * stride, pinned.addressOf(0), stride.convert())
        }
    }

    private companion object {
        /** What the padding holds, which no sample is read from. */
        const val PAD: Byte = 0x55
    }
}
