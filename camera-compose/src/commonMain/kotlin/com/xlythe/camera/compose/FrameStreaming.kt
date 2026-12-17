package com.xlythe.camera.compose

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where [streamFrames] sends a session's live frames: a link to a peer that the app supplies,
 * such as a socket, a WebRTC track, or a [FrameLoopback] in the same process. The library opens
 * no connection of its own, so streaming needs no permission beyond the camera's, and what
 * leaves the device, and to whom, is the transport's to decide.
 */
public fun interface FrameTransport {
    /**
     * Sends [frame] to the peer, taking as long as the peer does. [frame] is a copy, which
     * stays valid after this returns. A slow peer builds no queue: while this runs, the stream
     * keeps only the camera's newest frame, and that is the next one sent. Throwing ends the
     * stream, as for a peer that's gone.
     */
    public suspend fun send(frame: CameraFrame)
}

/**
 * Streams the open camera's frames to [transport] until the caller is cancelled or [transport]
 * throws, which this rethrows. It follows the session as [analyzeFrames] does: frames come
 * while a camera is open and streaming, and from the next camera opened. Analyzers and other
 * streams take the same frames beside it, each at its own pace. Each frame carries the
 * camera's [CameraFrame.timestampNanos], so a peer can order the frames and pace them, and its
 * [CameraFrame.droppedFrames] counts the frames the peer was too slow for, as well as the
 * camera's own.
 *
 * Once this returns, the camera's frames stop, and a frame that was waiting is dropped, so a
 * stream started again, as for a peer that reconnects, begins with a frame from after it
 * started.
 *
 * ```
 * LaunchedEffect(session, peer) {
 *     session.streamFrames(FrameOptions(FrameFormat.YUV_420, maxDimension = 640)) { frame ->
 *         peer.write(frame) // the app's own encoding and connection
 *     }
 * }
 * ```
 */
@OptIn(ExperimentalAtomicApi::class)
public suspend fun CameraSession.streamFrames(
    options: FrameOptions = FrameOptions(),
    transport: FrameTransport,
): Nothing = coroutineScope {
    // The newest frame not yet sent: a slower peer replaces it, never queues. A frame takes on
    // the count of the one it replaces before anyone can take it, so none goes uncounted.
    val newest = AtomicReference<CameraFrame?>(null)
    // Says a frame is waiting in [newest].
    val waiting = Channel<Unit>(Channel.CONFLATED)
    launch {
        while (true) {
            waiting.receive()
            newest.exchange(null)?.let { transport.send(it) }
        }
    }
    analyzeFrames(options) { frame ->
        val copy = frame.copy()
        while (true) {
            val replaced = newest.load()
            copy.droppedFrames = frame.droppedFrames + (replaced?.let { it.droppedFrames + 1 } ?: 0)
            if (newest.compareAndSet(replaced, copy)) break
        }
        waiting.trySend(Unit)
    }
}

/**
 * A [FrameTransport] whose peer is in the same process: each frame sent shows in [frame], as a
 * remote preview would, after [delayMillis], as a slow link takes. For trying a stream's
 * lifecycle and backpressure without a network, and for showing what a peer sees.
 */
public class FrameLoopback(
    /** How long each frame takes to arrive, as a link's delay. */
    public val delayMillis: Long = 0,
) : FrameTransport {
    init {
        require(delayMillis >= 0) { "A delay can't be negative: $delayMillis" }
    }

    /** Written as each frame arrives. */
    private val arrived = MutableStateFlow<CameraFrame?>(null)

    /** The newest frame to have arrived, or null before the first. */
    public val frame: StateFlow<CameraFrame?> = arrived.asStateFlow()

    override suspend fun send(frame: CameraFrame) {
        if (delayMillis > 0) delay(delayMillis)
        arrived.value = frame
    }
}

/**
 * This frame's pixels as an image to draw, as they came from the camera: not yet turned by
 * [CameraFrame.rotationDegrees] nor mirrored. For drawing a frame that stays valid, as a
 * [FrameLoopback] receives, or one in the analyzer call that received it.
 */
public fun CameraFrame.toImageBitmap(): ImageBitmap {
    val bgra = ByteArray(width * height * 4)
    FramePixels.toBgra(format, planeBytes(), width, height, width, height, bgra)
    return bgraImageBitmap(bgra, width, height)
}

/** This frame's planes as bytes of their own. */
private fun CameraFrame.planeBytes(): List<PlaneBytes> = planes.map { plane ->
    val bytes = ByteArray(plane.size)
    plane.copyTo(bytes)
    PlaneBytes(bytes, 0, plane.rowStride, plane.pixelStride)
}

/** A copy of this frame whose planes are bytes of their own, valid after the analyzer returns. */
internal fun CameraFrame.copy(): CameraFrame {
    val copied = planes.map { plane ->
        val bytes = ByteArray(plane.size)
        plane.copyTo(bytes)
        FramePlane(plane.rowStride, plane.pixelStride, ArrayPlaneData(bytes))
    }
    return CameraFrame(
        width, height, format, copied, rotationDegrees, mirrored, timestampNanos,
        sensorTurn, sensorMirrored, details,
    ).also { it.motion = motion }
}

/** The [width] by [height] picture in [bgra], rows of four bytes a pixel, as an image. */
internal expect fun bgraImageBitmap(bgra: ByteArray, width: Int, height: Int): ImageBitmap
