package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetooth
import platform.AVFAudio.AVAudioSessionCategoryOptionDefaultToSpeaker
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.AVAudioTime
import platform.Foundation.NSError

/**
 * Streams the microphone through [AVAudioEngine], in the rate and channels the device captures,
 * stamped on the host clock a capture session stamps its frames on.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosMicrophone : MicrophoneSource {
    override fun start(sink: AudioSink, failed: (Throwable) -> Unit): AutoCloseable {
        val reason = allowRecording()
        if (reason != null) {
            failed(IllegalStateException(reason))
            return AutoCloseable {}
        }
        val engine = AVAudioEngine()
        val input = engine.inputNode
        val format = input.outputFormatForBus(0u)
        val rate = format.sampleRate.toInt()
        val channels = format.channelCount.toInt()
        if (rate <= 0 || channels <= 0) {
            failed(IllegalStateException("No microphone"))
            return AutoCloseable {}
        }
        input.installTapOnBus(0u, (rate / TAPS_PER_SECOND).toUInt(), format) { buffer, time ->
            val data = buffer?.floatChannelData ?: return@installTapOnBus
            val frames = buffer.frameLength.toInt()
            val samples = ShortArray(frames * channels)
            for (channel in 0 until channels) {
                val values = data[channel] ?: continue
                for (frame in 0 until frames) {
                    samples[frame * channels + channel] =
                        (values[frame].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
                }
            }
            val timestamp = if (time != null && time.hostTimeValid) {
                (AVAudioTime.secondsForHostTime(time.hostTime) * NANOS_PER_SECOND).toLong()
            } else {
                HostClock.nowNanos() - frames * NANOS_PER_SECOND.toLong() / rate
            }
            sink.onAudio(samples, rate, channels, timestamp)
        }
        engine.prepare()
        val error = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            if (engine.startAndReturnError(error.ptr)) null else error.value?.localizedDescription ?: "No microphone"
        }
        if (error != null) {
            input.removeTapOnBus(0u)
            failed(IllegalStateException(error))
            return AutoCloseable {}
        }
        return AutoCloseable {
            input.removeTapOnBus(0u)
            engine.stop()
        }
    }

    /**
     * Lets the app's audio session record where it can't yet, as a capture session with a
     * microphone does, mixing with other apps' sound; returns why it can't, or null.
     */
    private fun allowRecording(): String? = memScoped {
        val session = AVAudioSession.sharedInstance()
        val category = session.category
        if (category == AVAudioSessionCategoryPlayAndRecord || category == AVAudioSessionCategoryRecord) {
            return@memScoped null
        }
        val error = alloc<ObjCObjectVar<NSError?>>()
        val options = AVAudioSessionCategoryOptionMixWithOthers or
            AVAudioSessionCategoryOptionDefaultToSpeaker or AVAudioSessionCategoryOptionAllowBluetooth
        // The engine activates the session as it starts.
        if (!session.setCategory(AVAudioSessionCategoryPlayAndRecord, options, error.ptr)) {
            return@memScoped error.value?.localizedDescription ?: "The audio session can't record"
        }
        null
    }

    private companion object {
        /** How many times a second the engine hands sound over, at most. */
        const val TAPS_PER_SECOND = 50

        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
