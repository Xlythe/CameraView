package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.AudioSink
import com.xlythe.camera.compose.MicrophoneSource
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Streams [input]'s sound through GStreamer, as a recording captures it: 48 kHz stereo, stamped
 * on the system clock the frames are.
 */
internal class DesktopMicrophone(
    /** GStreamer. */
    private val runtime: MediaRuntime,
    /** The microphone, or null where the runtime has no microphone source. */
    private val input: () -> AudioInput?,
) : MicrophoneSource {
    override fun start(sink: AudioSink, failed: (Throwable) -> Unit): AutoCloseable {
        val source = input()
        if (source == null) {
            failed(IllegalStateException("No microphone source"))
            return AutoCloseable {}
        }
        val open = AtomicBoolean(true)
        val reader = thread(name = "camera.audio.stream", isDaemon = true) {
            val capture = try {
                AudioCapture.start(runtime, source)
            } catch (e: RuntimeException) {
                failed(e)
                return@thread
            }
            try {
                while (open.get()) {
                    val captured = capture.pull(PULL_NANOS) ?: continue
                    captured.use {
                        val samples = it.sample.read { data, size -> data.getShortArray(0, (size / 2).toInt()) }
                        sink.onAudio(samples, AudioCapture.SAMPLE_RATE, AudioCapture.CHANNELS, it.captureNanos)
                    }
                }
            } catch (e: IllegalStateException) {
                if (open.get()) failed(e)
            } finally {
                capture.close()
            }
        }
        return AutoCloseable {
            open.set(false)
            reader.join(CLOSE_MILLIS)
        }
    }

    private companion object {
        /** How long one wait for sound lasts, which is how long a close may wait for the reader. */
        const val PULL_NANOS = 100_000_000L

        /** How long a close waits for the reader to stop. */
        const val CLOSE_MILLIS = 2_000L
    }
}
