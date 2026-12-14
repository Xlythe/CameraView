package com.xlythe.camera.compose.media

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.roundToInt

/**
 * Where a recording's sound comes from: a GStreamer source element, such as the OS's microphone
 * source, set up by [properties]. Tests name `audiotestsrc` here, so no test opens a microphone.
 */
internal class AudioInput(
    /** The source element and any fixed arguments, in launch syntax, such as `osxaudiosrc`. */
    val element: String,
    /**
     * Properties set on the source after it's built, from their string forms: a microphone's
     * device ID, which may hold characters launch syntax would need quoted.
     */
    val properties: Map<String, String> = emptyMap(),
    /** A test's hook: sees the source's pipeline once it plays, to change the source as it runs. */
    val onStarted: (MediaPipeline) -> Unit = {},
    /**
     * A test's hook: sees each buffer as it was captured, with its capture time, before the
     * recording keeps or drops it and before the processor, gain and mute.
     */
    val onCaptured: (captureNanos: Long, samples: ShortArray) -> Unit = { _, _ -> },
) {
    companion object {
        /** The OS's default microphone, or null where the runtime has no microphone source. */
        fun defaultMicrophone(catalog: EncoderCatalog): AudioInput? =
            catalog.microphone()?.let { AudioInput(it) }

        /**
         * The microphone [deviceId] names, through the OS's microphone source: its ID as
         * GStreamer's device monitor gives it, which each source takes in its own property.
         */
        fun microphone(catalog: EncoderCatalog, deviceId: String): AudioInput? {
            val element = catalog.microphone() ?: return null
            val property = when (element) {
                "pipewiresrc" -> "target-object"
                else -> "device"
            }
            return AudioInput(element, mapOf(property to deviceId))
        }
    }
}

/**
 * Changes a recording's sound before it's encoded, as Android's `AudioProcessor` does: 16-bit
 * samples, channels interleaved, in place, one buffer at a time on the recording's sound thread.
 */
internal interface PcmProcessor {
    /** Called before the first buffer, with the rate and channel count of the ones to come. */
    fun onAudioStarted(sampleRate: Int, channelCount: Int) {}

    /** Changes [count] samples of [samples] from [offset], in place; a whole number of frames. */
    fun onProcessAudio(samples: ShortArray, offset: Int, count: Int)

    /** Called after the last buffer. */
    fun onAudioStopped() {}
}

/** How loud a buffer of a recording's sound is, as recorded: after the processor, gain and mute. */
internal data class AudioLevel(
    /** The loudest sample, in dB below full scale; [SILENCE] for none. */
    val peakDbfs: Double,
    /** The root mean square, in dB below full scale; [SILENCE] for none. */
    val rmsDbfs: Double,
) {
    companion object {
        /** What silence measures: the floor 16-bit samples reach. */
        const val SILENCE = -96.0

        /** No sound yet. */
        val NONE = AudioLevel(SILENCE, SILENCE)

        /** The level of [count] samples of [samples] from [offset]. */
        fun of(samples: ShortArray, offset: Int, count: Int): AudioLevel {
            if (count == 0) return NONE
            var peak = 0
            var squares = 0.0
            for (i in offset until offset + count) {
                val sample = samples[i].toInt()
                peak = maxOf(peak, abs(sample))
                squares += sample.toDouble() * sample
            }
            return AudioLevel(dbfs(peak.toDouble()), dbfs(sqrt(squares / count)))
        }

        private fun dbfs(value: Double): Double =
            if (value <= 0) SILENCE else maxOf(SILENCE, 20 * log10(value / FULL_SCALE))

        /** A 16-bit sample's full scale. */
        private const val FULL_SCALE = 32768.0
    }
}

/**
 * The sound path's settings while a recording runs: gain and mute, applied after the processor,
 * as on Android. Written from any thread and read on the sound thread.
 */
internal class AudioControls(
    /** The processor, or null for none. */
    val processor: PcmProcessor? = null,
) {
    /** Linear gain on every sample, clipped at full scale: 1 leaves the sound as it is. */
    @Volatile
    var gain: Float = 1f

    /** Whether the sound is silenced: the track goes on, recording silence. */
    @Volatile
    var muted: Boolean = false

    /** Applies the processor, gain and mute to [count] samples of [samples], in place. */
    fun apply(samples: ShortArray, count: Int) {
        processor?.onProcessAudio(samples, 0, count)
        if (muted) {
            samples.fill(0, 0, count)
            return
        }
        val gain = gain
        if (gain != 1f) {
            for (i in 0 until count) {
                samples[i] = (samples[i] * gain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }
}

/**
 * A live sound source running in a pipeline of its own on the system clock, whose buffers come out
 * as 16-bit stereo at [SAMPLE_RATE], each with the system clock time its first sample was captured.
 * The recording reads it on its own thread, through [pull], and closes it when it's done.
 */
internal class AudioCapture private constructor(
    /** The media runtime. */
    private val runtime: MediaRuntime,
    /** The pipeline, playing. */
    private val pipeline: MediaPipeline,
) : AutoCloseable {
    /** Where the converted buffers come out. */
    private val sink = pipeline.appSink("pcm")

    /**
     * The next buffer, waiting up to [timeoutNanos] for it, or null when none came. The caller
     * closes the sample.
     *
     * @throws IllegalStateException when the source has failed, as a microphone that's unplugged
     *   does, with GStreamer's reason
     */
    fun pull(timeoutNanos: Long): CapturedAudio? {
        val sample = sink.pull(timeoutNanos)
        if (sample == null) {
            val end = pipeline.awaitEnd(0)
            if (end is PipelineEnd.Failed) {
                throw IllegalStateException(listOfNotNull(end.message, end.details).joinToString(": "))
            }
            if (end is PipelineEnd.EndOfStream) throw IllegalStateException("The sound source ended")
            return null
        }
        val pts = runtime.ptsOf(sample)
        val capture = if (pts == GstConstants.CLOCK_TIME_NONE) {
            runtime.clockNanos()
        } else {
            runtime.baseTime(pipeline) + pts
        }
        return CapturedAudio(sample, capture)
    }

    /** Stops the source and releases it. */
    override fun close() = pipeline.close()

    companion object {
        /** The rate every recording's sound is converted to: what AAC encoders all take. */
        const val SAMPLE_RATE = 48_000

        /** The channels every recording's sound is converted to; a mono microphone fills both. */
        const val CHANNELS = 2

        /** Bytes in one frame: a 16-bit sample for each channel. */
        const val FRAME_BYTES = CHANNELS * 2

        /** The caps the buffers come out in. */
        const val CAPS =
            "audio/x-raw,format=S16LE,layout=interleaved,rate=$SAMPLE_RATE,channels=$CHANNELS"

        /**
         * Starts [input] on the system clock.
         *
         * @throws IllegalStateException when it can't start, as with no microphone, with
         *   GStreamer's reason
         */
        fun start(runtime: MediaRuntime, input: AudioInput): AudioCapture {
            val pipeline = runtime.pipeline(
                "${input.element} name=mic ! queue ! audioconvert ! audioresample ! $CAPS ! " +
                    "appsink name=pcm sync=false",
            )
            try {
                input.properties.forEach { (name, value) -> pipeline.set("mic", name, value) }
                runtime.useSystemClock(pipeline)
                if (!pipeline.play()) {
                    val end = pipeline.awaitEnd(START_TIMEOUT_NANOS)
                    val reason = (end as? PipelineEnd.Failed)
                        ?.let { listOfNotNull(it.message, it.details).joinToString(": ") }
                    throw IllegalStateException(reason ?: "The sound source didn't start")
                }
                input.onStarted(pipeline)
                return AudioCapture(runtime, pipeline)
            } catch (t: Throwable) {
                pipeline.close()
                throw t
            }
        }

        /** How long a source that refused to start has to say why. */
        private const val START_TIMEOUT_NANOS = 2_000_000_000L
    }
}

/** A buffer of sound, and the system clock time its first sample was captured. */
internal class CapturedAudio(
    /** The buffer, in [AudioCapture.CAPS]; the reader closes it. */
    val sample: MediaSample,
    /** When its first sample was captured, on the time base frames use. */
    val captureNanos: Long,
) : AutoCloseable {
    /** Lets go of the buffer. */
    override fun close() = sample.close()
}
