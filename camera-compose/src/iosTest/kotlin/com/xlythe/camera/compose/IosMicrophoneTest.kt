package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The microphone through [IosMicrophone]: the simulator's is the host's default input, and where
 * the host has none, the engine says so rather than streaming silence.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalForeignApi::class)
class IosMicrophoneTest {
    @Test
    fun theMicrophoneStreamsOnTheHostClockOrSaysWhyNot() {
        val chunks = AtomicReference(emptyList<Pair<AudioChunk, Long>>())
        val failure = AtomicReference<Throwable?>(null)
        val started = IosMicrophone().start(AudioChunker { chunk ->
            val arrived = HostClock.nowNanos()
            while (true) {
                val now = chunks.load()
                if (chunks.compareAndSet(now, now + (chunk to arrived))) break
            }
        }) { failure.store(it) }
        NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(2.0))
        started.close()
        val heard = chunks.load()
        val why = failure.load()
        if (heard.isEmpty()) {
            println("IOS microphone: none heard; ${why?.message}")
            assertTrue(why != null, "no sound, and no reason")
            return
        }
        val steps = heard.map { it.first.timestampNanos }.zipWithNext { a, b -> b - a }
        val lags = heard.map { (chunk, arrived) -> (arrived - chunk.timestampNanos) / 1_000_000 }
        println("IOS microphone: ${heard.size} chunks in 2 s, ${heard.first().first.sampleRate} Hz " +
            "x${heard.first().first.channelCount}, arrived ${lags.min()}..${lags.max()} ms after their first sample")
        assertTrue(heard.size in 80..101, "${heard.size} chunks of 20 ms in 2 s")
        assertTrue(steps.all { abs(it - 20_000_000L) < 2_000_000L }, "chunks follow on: $steps")
        assertTrue(lags.all { it in 0..300 }, "arrived after their sound by $lags ms")
    }
}
