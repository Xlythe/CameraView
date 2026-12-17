package com.xlythe.camera.compose

import android.Manifest
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The device's own microphone, streamed through [AndroidMicrophone]. */
@RunWith(AndroidJUnit4::class)
class MicrophoneStreamDeviceTest {
    @Test
    fun theMicrophoneStreamsTwentyMillisecondChunksOnTheFramesClock() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, Manifest.permission.RECORD_AUDIO)
        val chunks = CopyOnWriteArrayList<Pair<AudioChunk, Long>>()
        val failure = AtomicReference<Throwable?>()
        val started = AndroidMicrophone(instrumentation.targetContext)
            .start(AudioChunker { chunks += it to SystemClock.elapsedRealtimeNanos() }) { failure.set(it) }
        Thread.sleep(2_000)
        started.close()
        val stopped = chunks.size
        Thread.sleep(300)

        assertNull(failure.get())
        assertEquals(stopped, chunks.size, "nothing comes once it's closed")
        val steps = chunks.map { it.first.timestampNanos }.zipWithNext { a, b -> b - a }
        val lags = chunks.map { (chunk, arrived) -> (arrived - chunk.timestampNanos) / 1_000_000 }
        println("ANDROID microphone: ${chunks.size} chunks in 2 s, ${chunks.first().first.sampleRate} Hz " +
            "x${chunks.first().first.channelCount}, steps ${steps.min() / 1000}..${steps.max() / 1000} us, " +
            "arrived ${lags.min()}..${lags.max()} ms after their first sample")
        assertTrue(chunks.size in 85..101, "${chunks.size} chunks of 20 ms in 2 s")
        assertTrue(steps.all { abs(it - 20_000_000L) < 2_000_000L }, "chunks follow on: $steps")
        // Stamped on elapsedRealtimeNanos, which the camera's frames use: just before each arrives.
        assertTrue(lags.all { it in 0..300 }, "arrived after their sound by $lags ms")
    }
}
