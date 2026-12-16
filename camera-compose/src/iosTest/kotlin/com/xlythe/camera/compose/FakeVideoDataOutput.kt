@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.CoreMedia.CMSampleBufferRef
import platform.Foundation.NSLock
import kotlin.concurrent.Volatile

/**
 * A capture session's video data output as a test wants it. The session takes one at a time, as
 * a phone's may: adding a second while one is in fails. It hands over the frames a test pushes,
 * and records what it was asked.
 */
internal class FakeVideoDataOutput : VideoDataOutput {
    /** Guards everything below, which the session's threads and the test's share. */
    private val lock = NSLock()

    /** The pixel format of each time it was added, in order: null for the camera's own. */
    private val addedIn = mutableListOf<UInt?>()

    /** Each turn asked for, in order: null to turn back to the sensor's. */
    private val turned = mutableListOf<CaptureOrientation?>()

    /** How many times it was taken out of the session. */
    private var removed = 0

    /** Takes its frames while it's in the session. */
    private var frames: ((CMSampleBufferRef) -> Unit)? = null

    /** Hears of the frames it drops while it's in the session. */
    private var dropped: (() -> Unit)? = null

    /** Whether the session refuses it, as it refuses an output it has no room for. */
    var refuses = false

    /** How many times an add was refused. */
    private var refused = 0

    /** The pixel format of each time it was added, in order. */
    val adds: List<UInt?>
        get() = locked { addedIn.toList() }

    /** Each turn asked for, in order. */
    val turns: List<CaptureOrientation?>
        get() = locked { turned.toList() }

    /** How many times it was taken out of the session. */
    val removes: Int
        get() = locked { removed }

    /** How many times an add was refused. */
    val refusals: Int
        get() = locked { refused }

    /** Whether it's in the session now. */
    val isAdded: Boolean
        get() = locked { frames != null }

    override fun add(
        pixelFormat: UInt?,
        frames: (CMSampleBufferRef) -> Unit,
        dropped: () -> Unit,
    ): Boolean = locked {
        if (refuses || this.frames != null) {
            refused++
            return@locked false
        }
        addedIn += pixelFormat
        this.frames = frames
        this.dropped = dropped
        true
    }

    override fun turn(orientation: CaptureOrientation?) = locked { turned += orientation }

    override fun remove() = locked {
        if (frames != null) removed++
        frames = null
        dropped = null
    }

    /** Hands [sample] over, as the camera would, while the output is in the session. */
    fun push(sample: CMSampleBufferRef) {
        locked { frames }?.invoke(sample)
    }

    /** Drops a frame as late, as AVFoundation does while its queue is still busy. */
    fun drop() {
        locked { dropped }?.invoke()
    }

    /**
     * Pushes a [width] by [height] BGRA frame every 30th of a second in [scope], stamped on the
     * host clock as a camera stamps its own, while the output is in the session and until the
     * result is cancelled. Each pixel is [colour]'s 0xRRGGBB for it, mid grey unless it says.
     * Each frame's timestamp goes into [made].
     */
    fun streamLive(
        scope: CoroutineScope,
        width: Int,
        height: Int,
        made: Stamps,
        colour: (x: Int, y: Int) -> Int = { _, _ -> GREY },
    ): Job =
        scope.launch {
            val start = HostClock.nowNanos()
            var index = 0L
            while (isActive) {
                val pts = start + index * FRAME_NANOS
                val wait = pts - HostClock.nowNanos()
                if (wait > 0) delay(wait / 1_000_000 + 1)
                if (isAdded) {
                    made.add(pts)
                    SampleBuffer.adopt(syntheticVideoBuffer(width, height, pts, FRAME_NANOS, colour))
                        .use { push(it.ref) }
                }
                index++
            }
        }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    private companion object {
        /** A frame's length at 30 frames a second. */
        const val FRAME_NANOS = 1_000_000_000L / 30

        /** A mid grey, as ARGB. */
        const val GREY = 0xFF808080.toInt()
    }
}

/** A recording's outputs over a session's shared [video] output, with no sound. */
internal class SharedRecordingOutputs(
    /** The session's video data output. */
    private val video: SharedVideoOutput,
) : RecordingOutputs {
    /** Where frames go now. */
    @Volatile
    private var sink: SampleSink? = null

    /** Whether the session took the output. */
    val isAdded: Boolean = video.startRecording { buffer -> sink?.video(buffer) }

    override val audioFormat: AudioTrackFormat? = null

    override fun lock(orientation: CaptureOrientation) = video.lock(orientation)

    override fun send(sink: SampleSink?) {
        this.sink = sink
    }

    override fun close() {
        sink = null
        if (isAdded) video.stopRecording()
    }
}

/** Timestamps that the test's threads add to and read. */
internal class Stamps {
    /** Guards [stamps]. */
    private val lock = NSLock()

    /** The timestamps, in the order they came. */
    private val stamps = mutableListOf<Long>()

    /** Adds [nanos]. */
    fun add(nanos: Long) {
        lock.lock()
        stamps += nanos
        lock.unlock()
    }

    /** The timestamps so far, in the order they came. */
    fun toList(): List<Long> {
        lock.lock()
        try {
            return stamps.toList()
        } finally {
            lock.unlock()
        }
    }
}
