package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AudioStreamingTest {
    /** A microphone a test speaks into, one 20 ms chunk at a time. */
    private class FakeMicrophone : MicrophoneSource {
        /** Every start, in order. */
        val starts = mutableListOf<Started>()

        /** One start of the microphone. */
        class Started(
            /** Where its sound goes. */
            val sink: AudioSink,
            /** Where its failure goes. */
            val failed: (Throwable) -> Unit,
        ) : AutoCloseable {
            /** Whether the stream closed it. */
            var closed = false

            /** Hands over chunk [index]: 20 ms at 48 kHz mono, each sample [index]. */
            fun say(index: Int) = sink.onAudio(
                ShortArray(SAMPLES) { index.toShort() }, RATE, 1, index * CHUNK_NANOS)

            override fun close() {
                closed = true
            }
        }

        override fun start(sink: AudioSink, failed: (Throwable) -> Unit): AutoCloseable =
            Started(sink, failed).also { starts += it }
    }

    /** A peer that keeps each chunk, and may hold up the next send. */
    private class Peer : AudioTransport {
        /** Each chunk sent, in order. */
        val chunks = mutableListOf<AudioChunk>()

        /** What the next send waits on, or null for none. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun send(chunk: AudioChunk) {
            chunks += chunk
            gate?.await()
        }
    }

    /** A session whose provider has [microphone], with its permission at [permission]. */
    private fun TestScope.sessionWith(
        microphone: MicrophoneSource?,
        permission: PermissionStatus = PermissionStatus.GRANTED,
    ): CameraSession {
        val provider = FakeCameraProvider(microphone = permission).also { it.microphone = microphone }
        return CameraSession(provider, backgroundScope).also { runCurrent() }
    }

    @Test
    fun soundOfAnyLengthIsCutIntoChunksStampedByTheirFirstSample() {
        val chunks = mutableListOf<AudioChunk>()
        val chunker = AudioChunker { chunks += it }
        // 7 ms pieces of 48 kHz stereo, then more after a gap of a second.
        var at = 1_000L
        repeat(9) {
            chunker.onAudio(ShortArray(336 * 2), RATE, 2, at)
            at += 7_000_000L
        }
        chunker.onAudio(ShortArray(960 * 2), RATE, 2, at + 1_000_000_000L)

        assertEquals(listOf(1_920, 1_920, 1_920, 288, 1_920), chunks.map { it.samples.size })
        assertEquals(
            listOf(1_000L, 20_001_000L, 40_001_000L, 60_001_000L, at + 1_000_000_000L),
            chunks.map { it.timestampNanos })
        assertEquals(20_000_000L, chunks[0].durationNanos)
        assertEquals(2, chunks[0].channelCount)
    }

    @Test
    fun aSlowPeerGetsTheLatestHalfSecondAndHearsWhatItMissed() = runTest {
        val microphone = FakeMicrophone()
        val session = sessionWith(microphone)
        val peer = Peer().apply { gate = CompletableDeferred() }
        backgroundScope.launch { session.streamAudio(peer) }
        runCurrent()
        val started = microphone.starts.single()

        started.say(0)
        runCurrent()
        for (index in 1..30) started.say(index)
        peer.gate!!.complete(Unit)
        peer.gate = null
        runCurrent()

        // Chunk 0 was with the peer; 25 of the next 30 waited, and the oldest 5 were dropped.
        assertEquals(listOf(0) + (6..30).toList(), peer.chunks.map { it.samples[0].toInt() })
        assertEquals(5, peer.chunks[1].droppedChunks)
        assertEquals(0, peer.chunks[2].droppedChunks)
        assertEquals(6 * CHUNK_NANOS, peer.chunks[1].timestampNanos)
    }

    @Test
    fun aPeerThatThrowsEndsTheStreamAndStopsTheMicrophone() = runTest {
        val microphone = FakeMicrophone()
        val session = sessionWith(microphone)
        val stream = backgroundScope.async {
            runCatching { session.streamAudio { throw IllegalStateException("The peer left") } }.exceptionOrNull()
        }
        runCurrent()
        microphone.starts.single().say(0)
        runCurrent()

        val failure = assertIs<IllegalStateException>(stream.await())
        assertEquals("The peer left", failure.message)
        assertTrue(microphone.starts.single().closed)
    }

    @Test
    fun aPeerThatReconnectsHearsNothingStale() = runTest {
        val microphone = FakeMicrophone()
        val session = sessionWith(microphone)
        val first = Peer().apply { gate = CompletableDeferred() }
        val stream = backgroundScope.launch { session.streamAudio(first) }
        runCurrent()
        microphone.starts[0].say(0)
        microphone.starts[0].say(1)
        runCurrent()
        stream.cancel()
        runCurrent()
        assertTrue(microphone.starts[0].closed, "the first stream's microphone stops")

        val second = Peer()
        backgroundScope.launch { session.streamAudio(second) }
        runCurrent()
        microphone.starts[1].say(7)
        runCurrent()
        assertEquals(listOf(7), second.chunks.map { it.samples[0].toInt() })
    }

    @Test
    fun aMicrophoneThatFailsEndsTheStream() = runTest {
        val microphone = FakeMicrophone()
        val session = sessionWith(microphone)
        val stream = backgroundScope.async { runCatching { session.streamAudio(Peer()) }.exceptionOrNull() }
        runCurrent()
        microphone.starts.single().failed(IllegalStateException("Unplugged"))
        runCurrent()
        assertEquals("Unplugged", assertIs<IllegalStateException>(stream.await()).message)
        assertTrue(microphone.starts.single().closed)
    }

    @Test
    fun streamingNeedsTheMicrophonePermissionAndAMicrophone() = runTest {
        val denied = sessionWith(FakeMicrophone(), PermissionStatus.DENIED)
        val refused = assertFailsWith<CaptureException> { denied.streamAudio(Peer()) }
        assertEquals(
            CaptureFailure.Unavailable(
                UnavailableReason.PermissionRequired(Permission.MICROPHONE, PermissionStatus.DENIED)),
            refused.failure)

        val none = sessionWith(null)
        val unsupported = assertFailsWith<CaptureException> { none.streamAudio(Peer()) }
        assertIs<CaptureFailure.Unsupported>(unsupported.failure)
    }

    @Test
    fun aLoopbackDeliversEachChunkAfterItsDelay() = runTest {
        val loopback = AudioLoopback(delayMillis = 150)
        val chunk = AudioChunk(ShortArray(SAMPLES), RATE, 1, 0)
        launch { loopback.send(chunk) }
        advanceTimeBy(149)
        assertNull(loopback.chunk.value)
        advanceTimeBy(2)
        assertEquals(chunk, loopback.chunk.value)
    }

    private companion object {
        /** The fake's rate. */
        const val RATE = 48_000

        /** Samples in one of the fake's chunks. */
        const val SAMPLES = 960

        /** How long one of the fake's chunks lasts. */
        const val CHUNK_NANOS = 20_000_000L
    }
}
