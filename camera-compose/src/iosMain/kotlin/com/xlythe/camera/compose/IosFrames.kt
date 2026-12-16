@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.posix.memcpy
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a capture session's frames come out for analysis: AVFoundation's video data output, or a
 * test's stand-in for it. Driven from the session queue only.
 */
internal interface FrameOutput {
    /**
     * Starts handing [listener] the camera's frames as Core Video's [pixelFormat], on a queue of
     * the output's own, one at a time: a frame that comes while [listener] runs is dropped, so
     * each is the newest when it's handed over. Says whether the session took the output.
     */
    fun start(pixelFormat: UInt, listener: FrameListener): Boolean

    /** Stops handing frames over, and takes the output out of the session. */
    fun stop()
}

/** Takes the frames a [FrameOutput] hands over. */
internal fun interface FrameListener {
    /**
     * Takes [pixels], taken at [timestampNanos] on the host clock, valid until this returns: as
     * the sensor reads them, or where a recording has turned and mirrored them as its preview
     * shows them, as [turnedTo] says; captured as [details] says.
     */
    fun onFrame(
        pixels: CVPixelBufferRef,
        timestampNanos: Long,
        turnedTo: CaptureOrientation?,
        details: FrameDetails,
    )
}

/**
 * An iOS camera's frames, through its session's [FrameOutput]: YUV as AVFoundation captures it,
 * or BGRA, which it also streams without converting; either scaled where it's larger than asked.
 *
 * AVFoundation hands the frames over unturned and unmirrored, so each says the turn the
 * interface's [orientation] needs, as the preview turns with the interface, and a front camera's
 * say they're mirrored, as its preview is. While a recording shares the output and has turned
 * and mirrored the frames as its preview showed them, each says only what's left to do.
 */
internal class IosFrames(
    /** The session queue. */
    private val queue: SerialQueue,
    /** The open session's output, read on [queue]; null while there's none. */
    private val output: () -> FrameOutput?,
    /** Whether the camera faces the user, read on [queue] once it's open. */
    private val front: () -> Boolean,
    /** The interface's orientation. */
    private val orientation: InterfaceOrientation,
    /** The device's motion sensors, for analyzers that ask for the motion. */
    private val motion: DeviceMotion = CoreMotionDeviceMotion,
) : FrameSource {
    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable {
        val analysis = Analysis(options, sink)
        queue.async { analysis.begin() }
        return AutoCloseable {
            analysis.stopped.store(true)
            queue.async { analysis.end() }
        }
    }

    /** One start, from the output's frames to the sink. */
    private inner class Analysis(
        /** What the analyzer asked for. */
        val options: FrameOptions,
        /** Where frames go. */
        private val sink: FrameSink,
    ) : FrameListener {
        /** Whether it's closed, from any thread. */
        val stopped = AtomicBoolean(false)

        /** The output it started, on [queue]. */
        private var started: FrameOutput? = null

        /** Following the interface's orientation, while it runs. On [queue]. */
        private var following: AutoCloseable? = null

        /** Reading the device's motion, while it runs where it was asked to. On [queue]. */
        private var moving: AutoCloseable? = null

        /** Whether the camera faces the user. Written on [queue] before the output starts. */
        private var mirrored = false

        /** Converts or scales frames that aren't as asked. The output's queue only. */
        private val reshaper = FrameReshaper(options)

        /** A frame's planes' bytes, where it's converted. The output's queue only. */
        private val copies = arrayOf(ByteArray(0), ByteArray(0))

        fun begin() {
            if (stopped.load()) return
            val output = output() ?: return
            val format = when (options.format) {
                FrameFormat.YUV_420 -> kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
                FrameFormat.BGRA_8888 -> kCVPixelFormatType_32BGRA
            }
            mirrored = front()
            following = orientation.follow()
            if (options.motion) {
                // The sensor's pixels read as a portrait device's turned home edge right.
                val axes = cameraAxes(iosFrameTurn(INTERFACE_PORTRAIT, mirrored), mirrored)
                moving = motion.start { type, nanos, x, y, z ->
                    if (!stopped.load()) sink.onMotion(motionSampleOf(type, nanos, x, y, z, axes))
                }
            }
            if (output.start(format, this)) {
                started = output
            } else {
                end()
            }
        }

        fun end() {
            started?.stop()
            started = null
            following?.close()
            following = null
            moving?.close()
            moving = null
        }

        override fun onFrame(
            pixels: CVPixelBufferRef,
            timestampNanos: Long,
            turnedTo: CaptureOrientation?,
            details: FrameDetails,
        ) {
            if (stopped.load()) return
            val (turn, mirror) = if (turnedTo == null) {
                iosFrameTurn(orientation.value, mirrored) to mirrored
            } else {
                iosTurnedFrameTurn(orientation.value, turnedTo, mirrored)
            }
            // How a recording turned and mirrored the sensor's pixels, which detectors undo.
            val sensorTurn = turnedTo?.let { iosFrameTurn(it.videoOrientation, mirrored) } ?: 0
            val sensorMirrored = turnedTo?.mirrored ?: false
            withCameraFrame(
                pixels, turn, mirror, timestampNanos, reshaper, { index, size ->
                    if (copies[index].size < size) copies[index] = ByteArray(size)
                    copies[index]
                }, sensorTurn, sensorMirrored, details) { sink.onFrame(it) }
        }
    }
}

/** The orientation of the app's interface, which a camera's preview turns with. */
internal interface InterfaceOrientation {
    /** The orientation now, as UIInterfaceOrientation's raw value. Read from any thread. */
    val value: Long

    /** Keeps [value] up to date until the result is closed. From any thread. */
    fun follow(): AutoCloseable
}

/**
 * The clockwise turn that makes a frame upright in an interface in [orientation], a
 * UIInterfaceOrientation, for the back camera or the [front] one, as AVFoundation hands their
 * frames over unmirrored: both read as if the device were turned with its home edge to the
 * right. Unknown reads as portrait.
 */
internal fun iosFrameTurn(orientation: Long, front: Boolean): Int = when (orientation) {
    INTERFACE_LANDSCAPE_HOME_RIGHT -> if (front) 180 else 0
    INTERFACE_LANDSCAPE_HOME_LEFT -> if (front) 0 else 180
    INTERFACE_PORTRAIT_UPSIDE_DOWN -> 270
    else -> 90
}

/**
 * The clockwise turn and the mirroring that show a frame as the preview does in an interface in
 * [orientation], for the back camera or the [front] one, where AVFoundation has already turned
 * and mirrored the frame as [turnedTo] says, as it does for a recording. A frame turned for the
 * interface as it is now needs no turn, and one mirrored as the preview is needs no mirroring.
 */
internal fun iosTurnedFrameTurn(
    orientation: Long,
    turnedTo: CaptureOrientation,
    front: Boolean,
): Pair<Int, Boolean> {
    // How far an unmirrored frame turns from the orientation it was turned to to the one now;
    // mirroring a frame turns it the other way.
    val since = iosFrameTurn(orientation, front) - iosFrameTurn(turnedTo.videoOrientation, front)
    val turn = if (turnedTo.mirrored) -since else since
    return turn.mod(360) to (front != turnedTo.mirrored)
}

/** UIInterfaceOrientationPortrait. */
internal const val INTERFACE_PORTRAIT = 1L

/** UIInterfaceOrientationPortraitUpsideDown. */
internal const val INTERFACE_PORTRAIT_UPSIDE_DOWN = 2L

/** UIInterfaceOrientationLandscapeRight: the home edge on the right. */
internal const val INTERFACE_LANDSCAPE_HOME_RIGHT = 3L

/** UIInterfaceOrientationLandscapeLeft: the home edge on the left. */
internal const val INTERFACE_LANDSCAPE_HOME_LEFT = 4L

/**
 * Hands [block] [pixels] as a frame turned by [rotationDegrees] and [mirrored], taken at
 * [timestampNanos]: its own planes, locked for reading while [block] runs, where it's as
 * [reshaper] asks, or else converted through arrays [copyArray] lends, by plane and size.
 * [sensorTurn] and [sensorMirrored] say how the pixels were made from the sensor's, where a
 * recording turned them first, and [details] how the camera captured them.
 */
internal fun withCameraFrame(
    pixels: CVPixelBufferRef,
    rotationDegrees: Int,
    mirrored: Boolean,
    timestampNanos: Long,
    reshaper: FrameReshaper,
    copyArray: (index: Int, size: Int) -> ByteArray,
    sensorTurn: Int = 0,
    sensorMirrored: Boolean = false,
    details: FrameDetails = FrameDetails.NONE,
    block: (CameraFrame) -> Unit,
) {
    CVPixelBufferLockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
    try {
        val width = CVPixelBufferGetWidth(pixels).toInt()
        val height = CVPixelBufferGetHeight(pixels).toInt()
        val (format, planes) = planesOf(pixels, width, height) ?: return
        val frame = if (!reshaper.needsWork(format, width, height)) {
            CameraFrame(
                width, height, format,
                planes.map { FramePlane(it.rowStride, it.pixelStride, it) },
                rotationDegrees, mirrored, timestampNanos, sensorTurn, sensorMirrored, details)
        } else {
            reshaper.reshape(
                format, planes.map { it.copied(copyArray) }, width, height, rotationDegrees,
                mirrored, timestampNanos, sensorTurn, sensorMirrored, details)
        }
        block(frame)
    } finally {
        CVPixelBufferUnlockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
    }
}

/**
 * The planes of a locked [pixels] buffer, [width] by [height], in the layout it's in; null for a
 * layout the library doesn't read. Bi-planar YUV is three planes, U and V interleaved in the
 * second buffer, as Android has them.
 */
private fun planesOf(
    pixels: CVPixelBufferRef,
    width: Int,
    height: Int,
): Pair<FrameFormat, List<NativePlane>>? = when (CVPixelBufferGetPixelFormatType(pixels)) {
    kCVPixelFormatType_32BGRA -> {
        val stride = CVPixelBufferGetBytesPerRow(pixels).toInt()
        val base = CVPixelBufferGetBaseAddress(pixels)?.reinterpret<ByteVar>()
        base?.let {
            FrameFormat.BGRA_8888 to
                listOf(NativePlane(it, 0, stride, 4, stride * (height - 1) + width * 4, 0))
        }
    }
    kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
    kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange -> {
        val luma = CVPixelBufferGetBaseAddressOfPlane(pixels, 0u)?.reinterpret<ByteVar>()
        val chroma = CVPixelBufferGetBaseAddressOfPlane(pixels, 1u)?.reinterpret<ByteVar>()
        val lumaStride = CVPixelBufferGetBytesPerRowOfPlane(pixels, 0u).toInt()
        val chromaStride = CVPixelBufferGetBytesPerRowOfPlane(pixels, 1u).toInt()
        val chromaRows = (height + 1) / 2
        // Each interleaved row holds U and V for every other pixel: a byte a pixel.
        val chromaSize = chromaStride * (chromaRows - 1) + ((width + 1) / 2) * 2
        if (luma == null || chroma == null) {
            null
        } else {
            FrameFormat.YUV_420 to listOf(
                NativePlane(luma, 0, lumaStride, 1, lumaStride * (height - 1) + width, 0),
                NativePlane(chroma, 0, chromaStride, 2, chromaSize - 1, 1),
                NativePlane(chroma, 1, chromaStride, 2, chromaSize - 1, 1),
            )
        }
    }
    else -> null
}

/** A plane's bytes in a locked pixel buffer. */
private class NativePlane(
    /** The buffer the plane is in. */
    private val base: CPointer<ByteVar>,
    /** Where the plane's first sample is from [base]. */
    private val offset: Int,
    /** The bytes from one row to the next. */
    val rowStride: Int,
    /** The bytes from one sample to the next. */
    val pixelStride: Int,
    override val size: Int,
    /** Which of the frame's lent arrays a copy goes in: planes that share a buffer share one. */
    private val copyIndex: Int,
) : PlaneData {
    override fun copyTo(destination: ByteArray, offset: Int) {
        if (size == 0) return
        destination.usePinned {
            memcpy(it.addressOf(offset), base + this.offset, size.convert())
        }
    }

    /** The plane copied into an array [copyArray] lends. */
    fun copied(copyArray: (index: Int, size: Int) -> ByteArray): PlaneBytes {
        // A plane that shares its buffer copies all of it, and reads at its offset there.
        val bytes = copyArray(copyIndex, offset + size)
        if (offset + size > 0) {
            bytes.usePinned { memcpy(it.addressOf(0), base, (offset + size).convert()) }
        }
        return PlaneBytes(bytes, offset, rowStride, pixelStride)
    }
}
