package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs

/**
 * A stretch of the microphone's sound as it's streamed: 16-bit samples, the channels interleaved,
 * [CHUNK_MILLIS] long.
 */
public class AudioChunk internal constructor(
    /** The samples, each channel's in turn for each moment. */
    public val samples: ShortArray,
    /** Samples per second in each channel. */
    public val sampleRate: Int,
    /** How many channels [samples] interleaves. */
    public val channelCount: Int,
    /**
     * When the first sample was captured, in nanoseconds on the clock the platform's camera
     * frames are stamped on, so a peer lines the sound up with [CameraFrame.timestampNanos].
     */
    public val timestampNanos: Long,
) {
    /** How many chunks before this one the peer was too slow for, which never reached it. */
    public var droppedChunks: Int = 0
        internal set

    /** How long the chunk lasts, in nanoseconds. */
    public val durationNanos: Long
        get() = samples.size / channelCount * NANOS_PER_SECOND / sampleRate

    public companion object {
        /** How long each chunk is, in milliseconds. */
        public const val CHUNK_MILLIS: Int = 20

        /** How much sound waits for a slow peer, in milliseconds, before the oldest is dropped. */
        public const val BUFFER_MILLIS: Int = 500

        /** Nanoseconds in a second. */
        private const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

/**
 * Carries a stream's sound to a peer: a socket, a WebRTC track, or [AudioLoopback] in the same
 * process. The library opens no connection of its own; what leaves the device is the
 * transport's.
 */
public fun interface AudioTransport {
    /**
     * Sends [chunk], suspending as long as the link takes. Throwing ends the stream, as for a
     * peer that's gone.
     */
    public suspend fun send(chunk: AudioChunk)
}

/**
 * Streams the microphone's sound to [transport] until the caller is cancelled or [transport]
 * throws, which this rethrows. It runs with or without a camera open, beside the frames
 * [streamFrames] sends, whose timestamps its chunks share a clock with.
 *
 * ```
 * LaunchedEffect(session, peer) {
 *     launch { session.streamFrames(transport = peer.video) }
 *     session.streamAudio(peer.audio)
 * }
 * ```
 *
 * It needs [Permission.MICROPHONE], and nothing more: the library opens no connection. Chunks
 * come [AudioChunk.CHUNK_MILLIS] apart, in order. A slow peer never holds up the microphone or a
 * recording: up to [AudioChunk.BUFFER_MILLIS] of sound waits for it, and beyond that the oldest
 * is dropped, which the next chunk sent counts in [AudioChunk.droppedChunks].
 *
 * Once this returns, the stream's microphone stops and sound still waiting for the peer is
 * dropped, so a peer that reconnects on a new stream hears only what came after.
 *
 * @throws CaptureException with [CaptureFailure.Unavailable] where the microphone permission
 *     isn't granted, or with [CaptureFailure.Unsupported] where the device has no microphone.
 */
@OptIn(ExperimentalAtomicApi::class)
public suspend fun CameraSession.streamAudio(transport: AudioTransport): Nothing {
    val status = provider.permissionStatus(Permission.MICROPHONE).value
    if (status != PermissionStatus.GRANTED) {
        throw CaptureException(CaptureFailure.Unavailable(
            UnavailableReason.PermissionRequired(Permission.MICROPHONE, status)))
    }
    val microphone = provider.microphone ?: throw CaptureException(CaptureFailure.Unsupported)
    coroutineScope {
        val dropped = AtomicInt(0)
        val waiting = Channel<AudioChunk>(
            AudioChunk.BUFFER_MILLIS / AudioChunk.CHUNK_MILLIS, BufferOverflow.DROP_OLDEST,
        ) { dropped.addAndFetch(1) }
        launch {
            for (chunk in waiting) {
                chunk.droppedChunks = dropped.exchange(0)
                transport.send(chunk)
            }
        }
        val chunker = AudioChunker { waiting.trySend(it) }
        val failure = CompletableDeferred<Throwable>()
        val started = microphone.start(chunker) { failure.complete(it) }
        try {
            throw failure.await()
        } finally {
            started.close()
            waiting.cancel()
        }
    }
}

/**
 * An in-process peer for a stream's sound, as slow as a network's link where [delayMillis] says:
 * for a sample's or a test's own end of a stream.
 */
public class AudioLoopback(
    /** How long each chunk takes to arrive, in milliseconds. */
    public val delayMillis: Long = 0,
) : AudioTransport {
    /** The newest chunk to arrive. */
    private val arrived = MutableStateFlow<AudioChunk?>(null)

    /** The newest chunk to arrive, or null before any has. */
    public val chunk: StateFlow<AudioChunk?> = arrived.asStateFlow()

    override suspend fun send(chunk: AudioChunk) {
        if (delayMillis > 0) delay(delayMillis)
        arrived.value = chunk
    }
}

/**
 * Where a device's microphone sound comes from for [streamAudio], which each platform provides.
 */
internal fun interface MicrophoneSource {
    /**
     * Starts handing [sink] the microphone's sound, and returns at once, from any thread. Sound
     * goes to [sink] one call at a time on a thread of the platform's, until the result is
     * closed; a microphone that fails tells [failed] once, and hands over nothing more. Closing
     * never throws.
     */
    fun start(sink: AudioSink, failed: (Throwable) -> Unit): AutoCloseable
}

/** Takes sound from a [MicrophoneSource]. */
internal fun interface AudioSink {
    /**
     * Takes [samples], 16-bit and interleaved, valid only until this returns: [channelCount]
     * channels at [sampleRate], the first captured at [timestampNanos] on the frames' clock.
     */
    fun onAudio(samples: ShortArray, sampleRate: Int, channelCount: Int, timestampNanos: Long)
}

/**
 * Cuts sound of any length into [AudioChunk]s [AudioChunk.CHUNK_MILLIS] long for [chunks],
 * stamping each by its first sample. A gap in the sound, or a change of rate or channels, starts
 * a new chunk, and what was left of the last is sent short.
 */
internal class AudioChunker(
    /** Takes each chunk. */
    private val chunks: (AudioChunk) -> Unit,
) : AudioSink {
    /** The chunk being filled, or null. */
    private var pending: ShortArray? = null

    /** How many of [pending]'s samples are filled. */
    private var filled = 0

    /** [pending]'s first sample's timestamp. */
    private var start = 0L

    /** [pending]'s rate. */
    private var rate = 0

    /** [pending]'s channels. */
    private var channels = 0

    override fun onAudio(samples: ShortArray, sampleRate: Int, channelCount: Int, timestampNanos: Long) {
        if (channelCount <= 0 || sampleRate <= 0) return
        val expected = start + filled / channels.coerceAtLeast(1) * NANOS_PER_SECOND / rate.coerceAtLeast(1)
        if (pending != null && (sampleRate != rate || channelCount != channels ||
                abs(timestampNanos - expected) > GAP_NANOS)) {
            flush()
        }
        var offset = 0
        while (offset < samples.size) {
            val chunk = pending ?: ShortArray(sampleRate * AudioChunk.CHUNK_MILLIS / 1000 * channelCount).also {
                pending = it
                filled = 0
                rate = sampleRate
                channels = channelCount
                start = timestampNanos + offset / channelCount * NANOS_PER_SECOND / sampleRate
            }
            val count = minOf(chunk.size - filled, samples.size - offset)
            samples.copyInto(chunk, filled, offset, offset + count)
            filled += count
            offset += count
            if (filled == chunk.size) flush()
        }
    }

    /** Sends what [pending] holds. */
    private fun flush() {
        val chunk = pending ?: return
        pending = null
        if (filled > 0) chunks(AudioChunk(chunk.copyOf(filled), rate, channels, start))
    }

    private companion object {
        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000L

        /** How far sound may stray from where the last left off before it counts as a gap. */
        const val GAP_NANOS = 5_000_000L
    }
}
