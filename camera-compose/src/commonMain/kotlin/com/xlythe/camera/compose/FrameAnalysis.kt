package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Hands [analyzer] the open camera's frames, one at a time and newest first, until the caller is
 * cancelled. It follows the session: frames come while a camera is open and streaming, stop
 * while none is, and come from the next camera opened.
 *
 * ```
 * LaunchedEffect(session) {
 *     session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
 *         val luma = ByteArray(frame.planes[0].size)
 *         frame.planes[0].copyTo(luma)
 *         // ...
 *     }
 * }
 * ```
 *
 * [analyzer] runs on a thread of the platform's, never the caller's, and a frame is only valid
 * inside the call that received it. A slow analyzer never builds a queue: while it runs, the
 * camera keeps only its newest frame, and that is the next one handed over, so the preview and
 * any recording run on at their own rate and the analyzer sees the scene as it is now.
 *
 * Several calls can analyze one session's frames at once, as can [streamFrames], each in its
 * own options and at its own pace: a slow one never holds back the others, and each frame's
 * [CameraFrame.droppedFrames] counts what that one missed.
 *
 * Once this returns, by the caller's cancellation or by [analyzer] throwing, which it rethrows,
 * [analyzer] is never called again, and a call that was running has returned.
 */
public suspend fun CameraSession.analyzeFrames(
    options: FrameOptions = FrameOptions(),
    analyzer: (CameraFrame) -> Unit,
): Nothing {
    val failure = CompletableDeferred<Throwable>()
    val consumer = FrameHub.Consumer(options, FrameGate(analyzer, failure))
    coroutineScope {
        // Frames this one is handed beside others, which it takes at its own pace.
        launch(Dispatchers.Default) {
            for (frame in consumer.waiting) consumer.gate.onFrame(frame)
        }
        frameHub.add(consumer)
        try {
            throw failure.await()
        } finally {
            frameHub.remove(consumer)
            withContext(NonCancellable) {
                consumer.waiting.cancel()
                consumer.gate.close()
            }
        }
    }
}

/**
 * Shares a session's frames among everything that takes them at once: each [analyzeFrames]
 * call, a stream among them. While any are taking them, the camera's frame source runs in the
 * options that serve them all, restarted only when those change. One taker whose options those
 * are gets each frame as the platform hands it over, on the platform's thread; beside others,
 * each gets its own copy in its own options, newest first, on a thread of its own.
 */
internal class FrameHub(
    /** The session's scope, which the hub runs in. */
    scope: CoroutineScope,
    /** Where the open camera's frames come from, or null with none open. */
    private val sources: StateFlow<FrameSource?>,
    /** Held while the hub takes the camera's frames, which a panorama also takes. */
    private val frameUse: Mutex,
) {
    /** One taker of frames, in its [options], through its [gate]. */
    class Consumer(
        /** What it asked of the frames. */
        val options: FrameOptions,
        /** Lets frames through to it, one at a time. */
        val gate: FrameGate,
    ) {
        /** Its own copy of the newest frame, waiting while it takes another, beside others. */
        val waiting = Channel<CameraFrame>(Channel.CONFLATED) { replaced ->
            replaced.invalidate()
            gate.skipped()
        }

        /** Turns frames in the hub's options into its own. */
        val reshaper = FrameReshaper(options)
    }

    /** Everything taking frames now, in the order they came. */
    private val consumers = MutableStateFlow<List<Consumer>>(emptyList())

    init {
        scope.launch {
            combine(sources, consumers.map { merged(it) }.distinctUntilChanged()) { source, options ->
                if (source == null || options == null) null else source to options
            }.collectLatest { running ->
                val (source, options) = running ?: return@collectLatest
                frameUse.withLock {
                    val started = source.start(options, Sink(options))
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { started.close() }
                    }
                }
            }
        }
    }

    /** Starts handing [consumer] frames. */
    fun add(consumer: Consumer) = consumers.update { it + consumer }

    /** Stops handing [consumer] frames. */
    fun remove(consumer: Consumer) = consumers.update { it - consumer }

    /**
     * The options that serve every one of [takers], or null for none: one format where they
     * share it and YUV otherwise, as large as the largest asks, and motion where any wants it.
     */
    private fun merged(takers: List<Consumer>): FrameOptions? {
        if (takers.isEmpty()) return null
        val all = takers.map { it.options }
        return FrameOptions(
            format = all.map { it.format }.distinct().singleOrNull() ?: FrameFormat.YUV_420,
            maxDimension = if (all.any { it.maxDimension == null }) null else all.maxOf { it.maxDimension!! },
            motion = all.any { it.motion },
        )
    }

    /** Hands the camera's frames, in [options], to everything taking them. */
    private inner class Sink(
        /** The options the source runs in. */
        private val options: FrameOptions,
    ) : FrameSink {
        override fun onFrame(frame: CameraFrame) {
            val takers = consumers.value
            val only = takers.singleOrNull()
            if (only != null && only.options == options) {
                only.gate.onFrame(frame)
                return
            }
            try {
                val planes = frame.planes.map { plane ->
                    val bytes = ByteArray(plane.size)
                    plane.copyTo(bytes)
                    PlaneBytes(bytes, 0, plane.rowStride, plane.pixelStride)
                }
                for (taker in takers) {
                    val own = taker.reshaper.reshape(
                        frame.format, planes, frame.width, frame.height, frame.rotationDegrees,
                        frame.mirrored, frame.timestampNanos, frame.sensorTurn, frame.sensorMirrored,
                        frame.details,
                    )
                    if (taker.waiting.trySend(own).isFailure) own.invalidate()
                }
            } finally {
                frame.invalidate()
            }
        }

        override fun onMotion(sample: MotionSample) {
            for (taker in consumers.value) if (taker.options.motion) taker.gate.onMotion(sample)
        }
    }
}

/**
 * Where an open camera's frames come from for analysis, which each platform provides for the
 * cameras it opens.
 */
internal fun interface FrameSource {
    /**
     * Starts handing [sink] the camera's frames in [options], and returns at once, from any
     * thread. Frames go to [sink] one call at a time, on a thread of the platform's, each the
     * newest the camera has when [sink] is free: one that arrives while [sink] runs replaces any
     * already waiting. They stop when the result is closed, or when the camera closes. Closing
     * never throws, and may come after the camera has closed.
     */
    fun start(options: FrameOptions, sink: FrameSink): AutoCloseable
}

/** Takes frames from a [FrameSource]. */
internal fun interface FrameSink {
    /** Takes [frame], which is only valid until this returns. */
    fun onFrame(frame: CameraFrame)

    /**
     * Takes a reading of the device's motion in the camera's axes, from any thread, where the
     * frames were asked for with [FrameOptions.motion]: the next frame after it carries it.
     */
    fun onMotion(sample: MotionSample) {}
}

/**
 * Lets frames through to an analyzer until it's closed, and once closed, waits for a call that
 * is running to return, so nothing reaches the analyzer after [close]. A frame is only valid
 * during its call, so it's invalidated as the call returns. A failure of the analyzer is told to
 * [failure], and lets nothing more through.
 *
 * Each frame let through says how many the analyzer missed since the last: from the frames'
 * places among all the camera captured where the platform numbers them, and otherwise from the
 * frames the gate itself turned away. Each carries the motion readings handed to the gate up to
 * its timestamp, turned into its axes.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FrameGate(
    /** The app's analyzer. */
    private val analyzer: (CameraFrame) -> Unit,
    /** Hears the analyzer's failure, if it fails. */
    private val failure: CompletableDeferred<Throwable>,
) : FrameSink {
    /** [IDLE], [BUSY], [CLOSING] or [CLOSED]. */
    private val state = AtomicInt(IDLE)

    /** Completed by the last call once [close] has waited for it. */
    private val drained = CompletableDeferred<Unit>()

    /** How many frames reached the analyzer. */
    private val analyzed = AtomicInt(0)

    /** The motion readings not yet handed over with a frame. */
    private val motion = MotionBuffer()

    /** How many frames the gate turned away since the last it let through. */
    private val refused = AtomicInt(0)

    /** The last let-through frame's place among the camera's, or -1. Read and written while BUSY. */
    private var lastSequence = -1L

    /** How many frames reached the analyzer, for tests and measurements. */
    val analyzedFrames: Int
        get() = analyzed.load()

    override fun onFrame(frame: CameraFrame) {
        // A frame that comes while another is analyzed, as a platform's second thread may hand
        // one, is dropped: the camera's next frame is newer.
        if (!state.compareAndSet(IDLE, BUSY)) {
            refused.addAndFetch(1)
            return
        }
        try {
            analyzed.addAndFetch(1)
            frame.droppedFrames = dropped(frame.details.sequence, refused.exchange(0))
            frame.motion = motion.takeUntil(frame.timestampNanos).map {
                it.inFrame(frame.sensorTurn, frame.sensorMirrored)
            }
            analyzer(frame)
        } catch (e: Throwable) {
            failure.complete(e)
            state.store(CLOSING)
        } finally {
            frame.invalidate()
            if (!state.compareAndSet(BUSY, IDLE)) {
                state.store(CLOSED)
                drained.complete(Unit)
            }
        }
    }

    override fun onMotion(sample: MotionSample) {
        motion.add(sample)
    }

    /** Counts a frame that was meant for the analyzer and replaced by a newer one first. */
    fun skipped() {
        refused.addAndFetch(1)
    }

    /**
     * How many frames came between the last let through and this one, at [sequence]: the gap
     * between their places where both are known and in order (a camera that switched counts
     * again from its own start), or else the [refused] frames the gate turned away.
     */
    private fun dropped(sequence: Long, refused: Int): Int {
        val last = lastSequence
        lastSequence = sequence
        if (sequence < 0) return refused
        if (last < 0 || sequence <= last) return 0
        return (sequence - last - 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** Lets nothing more through, and returns once no call is running. */
    suspend fun close() {
        while (true) {
            when (state.load()) {
                IDLE -> if (state.compareAndSet(IDLE, CLOSED)) return
                BUSY -> if (state.compareAndSet(BUSY, CLOSING)) break
                CLOSING -> break
                else -> return
            }
        }
        drained.await()
    }

    private companion object {
        /** No call is running, and frames get through. */
        const val IDLE = 0

        /** A call is running. */
        const val BUSY = 1

        /** A call is running, and once it returns, nothing gets through. */
        const val CLOSING = 2

        /** Nothing gets through, and no call is running. */
        const val CLOSED = 3
    }
}
