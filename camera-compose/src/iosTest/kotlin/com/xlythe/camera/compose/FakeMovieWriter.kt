package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/** Fails unless [actual] is within [tolerance] of [expected]. */
internal fun assertNear(expected: Long, actual: Long, tolerance: Long, what: String) {
    kotlin.test.assertTrue(kotlin.math.abs(actual - expected) <= tolerance, "$what: $actual, not $expected")
}

/** Counts the fake buffers not yet closed, so a test can see the recorder lets go of each. */
internal class BufferLedger {
    /** Buffers open now. */
    var open = 0
}

/** The capture clock, set by the test. */
internal class FakeClock(
    /** Now, in nanoseconds. */
    var now: Long,
) : CaptureClock {
    override fun nowNanos(): Long = now
}

/**
 * A frame or a run of sound with no pixels or samples in it: only its times, and, once the
 * recorder has copied it into the file's time, the stamp it was given.
 */
internal class FakeBuffer(
    override val ptsNanos: Long,
    override val durationNanos: Long,
    override val frames: Int,
    override val sampleRate: Int,
    override val width: Int,
    override val height: Int,
    /** Counts it while it's open. */
    private val ledger: BufferLedger,
    /** The first of the original's sample frames it holds. */
    val firstFrame: Int = 0,
    /** Its stamp in the file's time, in ticks of [timescale], once the recorder has given it one. */
    val stamp: Long? = null,
    /** Ticks a second of [stamp]. */
    val timescale: Int = 0,
) : MediaBuffer {
    /** Whether it's been closed. */
    private var closed = false

    init {
        ledger.open++
    }

    override fun retain(): MediaBuffer =
        FakeBuffer(
            ptsNanos, durationNanos, frames, sampleRate, width, height, ledger, firstFrame, stamp,
            timescale)

    override fun copy(first: Int, count: Int, time: Long, timescale: Int, crop: PixelRect?): MediaBuffer =
        FakeBuffer(
            ptsNanos, durationNanos, if (sampleRate > 0) count else 1, sampleRate,
            crop?.width ?: width, crop?.height ?: height, ledger, firstFrame + first, time, timescale)

    /** The frame as it is, since it has no pixels to draw on. */
    override fun drawn(effects: CoreImageEffects, visible: Rect?, pool: PixelPool): MediaBuffer? =
        if (sampleRate > 0) null else retain()

    override fun close() {
        if (closed) return
        closed = true
        ledger.open--
    }
}

/** A run of sound as the fake writer was handed it. */
internal data class WrittenSound(
    /** The first sample frame of the original buffer it holds. */
    val first: Int,
    /** How many sample frames it holds. */
    val count: Int,
    /** Where it starts in the file, in sample frames. */
    val fileFrame: Long,
)

/**
 * A writer that records what it's handed, and writes [bytesPerFrame] bytes to its file for each
 * frame, so the file grows as a real one does.
 */
internal class FakeMovieWriter(
    /** The file. */
    val path: String,
    /** What it was asked to hold. */
    val format: MovieFormat,
    /** Bytes written for each frame. */
    private val bytesPerFrame: Int,
) : MovieWriter {
    /** Each frame's time in the file, in nanoseconds. */
    val video = mutableListOf<Long>()

    /** Each run of sound. */
    val audio = mutableListOf<WrittenSound>()

    /** Whether the encoder takes frames now, as a live one sometimes doesn't. */
    var ready = true

    /** The error to fail with from now on, or null. */
    var failWith: Long? = null

    /** The error to fail finishing with, or null. */
    var finishFailure: Long? = null

    /** Whether [finish] was called. */
    var finished = false

    /** Whether [cancel] was called. */
    var cancelled = false

    override fun start(): Boolean {
        FileSystem.SYSTEM.write(path.toPath(), mustCreate = true) { write(ByteArray(HEADER_BYTES)) }
        return true
    }

    override fun appendVideo(buffer: MediaBuffer): Boolean {
        if (failWith != null || !ready) return false
        val fake = buffer as FakeBuffer
        video += fake.stamp!! * 1_000_000_000L / fake.timescale
        FileSystem.SYSTEM.appendingSink(path.toPath()).buffer().use { it.write(ByteArray(bytesPerFrame)) }
        return true
    }

    override fun appendAudio(buffer: MediaBuffer): Boolean {
        if (failWith != null) return false
        val fake = buffer as FakeBuffer
        check(fake.timescale == fake.sampleRate) { "sound is stamped in its own samples" }
        audio += WrittenSound(fake.firstFrame, fake.frames, fake.stamp!!)
        return true
    }

    override val errorCode: Long?
        get() = failWith

    override val bytesWritten: Long
        get() = FileSystem.SYSTEM.metadataOrNull(path.toPath())?.size ?: 0

    override fun finish(done: (Long?) -> Unit) {
        finished = true
        done(finishFailure)
    }

    override fun cancel() {
        cancelled = true
    }

    companion object {
        /** What the file starts with. */
        const val HEADER_BYTES = 1_000
    }
}

/** Makes fake writers, and says it encodes what [codecs] holds. */
internal class FakeMovieWriters(
    /** The codecs it encodes. */
    private val codecs: Set<VideoCodec> = setOf(VideoCodec.H264),
    /** Whether it refuses to make a writer, as AVFoundation does for settings it can't apply. */
    var refuse: Boolean = false,
    /** Bytes each writer writes for each frame. */
    private val bytesPerFrame: Int = 10_000,
) : MovieWriters {
    /** The writers made, in order. */
    val created = mutableListOf<FakeMovieWriter>()

    override fun supports(codec: VideoCodec): Boolean = codec in codecs

    override fun create(path: String, format: MovieFormat): MovieWriter? =
        if (refuse) null else FakeMovieWriter(path, format, bytesPerFrame).also { created += it }
}
