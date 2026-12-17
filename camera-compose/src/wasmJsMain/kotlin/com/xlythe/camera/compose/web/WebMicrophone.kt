package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.AudioSink
import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.CaptureFailure
import com.xlythe.camera.compose.MicrophoneSource
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.UnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlinx.coroutines.launch

/**
 * The browser's microphone for streaming: the stream getUserMedia gives, read through Web Audio
 * as 16-bit samples at the audio context's rate, stamped on the page's clock as frames are.
 */
internal class WebMicrophone(
    /** Where the microphone is opened. */
    private val scope: CoroutineScope,
) : MicrophoneSource {
    override fun start(sink: AudioSink, failed: (Throwable) -> Unit): AutoCloseable {
        var listening: ListeningJs? = null
        var closed = false
        val job = scope.launch {
            val answer = userMedia(false, "", 0, 0, 0.0).await<UserMediaJs>()
            val stream = answer.stream ?: return@launch failed(
                CaptureException(
                    when (answer.error) {
                        "NotAllowedError", "SecurityError" -> CaptureFailure.Unavailable(
                            UnavailableReason.PermissionRequired(Permission.MICROPHONE, PermissionStatus.DENIED))
                        "NotFoundError" -> CaptureFailure.Unsupported
                        else -> CaptureFailure.SystemError(0)
                    },
                ),
            )
            if (closed) return@launch stopStream(stream)
            listening = listen(stream) { bytes, rate, channels, timeMillis ->
                if (!closed) {
                    val raw = bytes.toByteArray()
                    // Little-endian 16-bit samples, as an Int16Array holds them.
                    val samples = ShortArray(raw.size / 2) {
                        ((raw[2 * it].toInt() and 0xFF) or (raw[2 * it + 1].toInt() shl 8)).toShort()
                    }
                    sink.onAudio(samples, rate, channels, (timeMillis * NANOS_PER_MILLI).toLong())
                }
            }
        }
        return AutoCloseable {
            closed = true
            job.cancel()
            listening?.let(::stopListening)
        }
    }

    private companion object {
        /** Nanoseconds in a millisecond. */
        const val NANOS_PER_MILLI = 1_000_000.0
    }
}
