package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.AudioChunk
import com.xlythe.camera.compose.AudioChunker
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The desktop's microphone stream, through GStreamer, from a live test tone. */
class DesktopMicrophoneTest {
    @Test
    fun aToneStreamsInTwentyMillisecondChunksOnTheFramesClock() {
        val runtime = MediaRuntime.get()
        val chunks = CopyOnWriteArrayList<Pair<AudioChunk, Long>>()
        val failure = AtomicReference<Throwable?>()
        val microphone = DesktopMicrophone(runtime) { TONE }
        val chunker = AudioChunker { chunks += it to System.nanoTime() }
        val started = microphone.start(chunker) { failure.set(it) }
        Thread.sleep(2_000)
        started.close()
        val stopped = chunks.size
        Thread.sleep(300)

        assertNull(failure.get())
        assertEquals(stopped, chunks.size, "nothing comes once it's closed")
        val stamps = chunks.map { it.first.timestampNanos }
        val steps = stamps.zipWithNext { a, b -> b - a }
        val lags = chunks.map { (chunk, arrived) -> (arrived - chunk.timestampNanos) / 1_000_000 }
        val level = chunks.last().first.samples.let { s -> sqrt(s.sumOf { it.toDouble() * it } / s.size) }
        println("DESKTOP microphone: ${chunks.size} chunks in 2 s, ${chunks.first().first.sampleRate} Hz " +
            "x${chunks.first().first.channelCount}, steps ${steps.toSet()} ns, arrived " +
            "${lags.minOrNull()}..${lags.maxOrNull()} ms after their first sample, level ${level.toInt()}")
        assertTrue(chunks.size in 90..101, "${chunks.size} chunks of 20 ms in 2 s")
        assertTrue(chunks.all { it.first.durationNanos == 20_000_000L })
        assertTrue(steps.all { abs(it - 20_000_000L) < 1_000_000L }, "chunks follow on: $steps")
        // Stamped on System.nanoTime's clock, which the frames use: just before each arrives.
        assertTrue(lags.all { it in 0..250 }, "arrived after their sound by $lags ms")
        assertTrue(level > 1_000, "the tone is heard: $level")
    }

    @Test
    fun aMicrophoneThatCantStartSaysSo() {
        val failure = AtomicReference<Throwable?>()
        val started = DesktopMicrophone(MediaRuntime.get()) { AudioInput("nosuchaudiosrc") }
            .start({ _, _, _, _ -> }) { failure.set(it) }
        val end = System.nanoTime() + 5_000_000_000L
        while (failure.get() == null && System.nanoTime() < end) Thread.sleep(20)
        started.close()
        println("DESKTOP a microphone that can't start: ${failure.get()?.message?.take(60)}")
        assertTrue(failure.get() != null, "it fails, and says why")
    }

    private companion object {
        /** A live 440 Hz tone in 10 ms buffers, as a microphone hands them over. */
        val TONE = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")
    }
}
