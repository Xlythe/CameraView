package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.Mp4Info
import com.xlythe.camera.compose.Mp4Priming
import com.xlythe.camera.compose.VideoGeometry
import com.xlythe.camera.compose.VideoJob
import com.xlythe.camera.compose.VideoTimeline
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** How each recording of an export is decoded, and the size and rate of the edited video. */
internal class TranscodePlan(
    /** Where each part plays. */
    val timeline: VideoTimeline,
    /** Each recording's part, as GStreamer decodes it. */
    val parts: List<PartPlan>,
    /** The edited video's width, in pixels. */
    val width: Int,
    /** Its height, in pixels. */
    val height: Int,
    /** Its frame rate at most, in frames a second: the first recording's. */
    val framesPerSecond: Int,
    /** The file of the sound that replaces the recorded sound, or null. */
    val replacement: String?,
    /** The file of the music under the sound, or null. */
    val music: String?,
    /** How loud the music is, from 0 to 1. */
    val musicVolume: Float,
) {
    /** Whether the edited video has sound. */
    val hasSound: Boolean get() = replacement != null || music != null || parts.any { it.sound }

    /** One recording's part. */
    class PartPlan(
        /** The recording's file. */
        val path: String,
        /** Where it plays. */
        val placed: VideoTimeline.Placed,
        /** videoflip's direction for its turn: its file's and the edit's together. */
        val direction: String,
        /** The pixels cropped from each side of the turned frame: left, top, right, bottom. */
        val crop: IntArray,
        /** Whether its recorded sound is heard. */
        val sound: Boolean,
    )

    companion object {
        /**
         * Plans [job], whose recordings' files say [infos].
         *
         * @throws MediaException with [MediaFailure.NotImplemented] where a recording has no video
         *     this reads
         */
        fun of(job: VideoJob, infos: List<Mp4Info?>): TranscodePlan {
            val videos = infos.map { it?.video ?: throw MediaException(MediaFailure.NotImplemented) }
            val timeline = VideoTimeline.of(job, infos.map { VideoGeometry.playLengthUs(it!!) })
            val geometry = VideoGeometry.of(job.edits, videos)
            val parts = job.recordings.mapIndexed { i, part ->
                TranscodePlan.PartPlan(
                    path = part.path,
                    placed = timeline.parts[i],
                    direction = DIRECTIONS.getValue(geometry.parts[i].turn),
                    crop = geometry.parts[i].crop,
                    sound = job.edits.sound.keepsRecorded && infos[i]!!.audio != null,
                )
            }
            return TranscodePlan(
                timeline, parts, geometry.width, geometry.height, VideoGeometry.framesPerSecond(videos.first()),
                job.replacement, job.music, job.edits.sound.musicVolume,
            )
        }

        /** videoflip's direction for each clockwise turn. */
        private val DIRECTIONS = mapOf(0 to "identity", 90 to "90r", 180 to "180", 270 to "90l")
    }
}

/**
 * Writes a [TranscodePlan] to an MP4 with the machine's GStreamer: each recording's part decoded,
 * turned, cropped, sized and retimed by its own pipeline, the parts joined here, crossfades and
 * the sound mixed here, and the result encoded by one pipeline into the file. Frames are passed
 * from pipeline to pipeline without copying, except the ones a crossfade mixes.
 */
internal class VideoTranscoder(
    /** The runtime. */
    private val runtime: MediaRuntime,
    /** The plan. */
    private val plan: TranscodePlan,
    /** The video encoder. */
    private val encoder: VideoEncoderChoice,
    /** The AAC encoder, where the video has sound. */
    private val audioEncoder: String?,
) {
    /** The edited video's length, in nanoseconds. */
    private val totalNanos = plan.timeline.lengthUs * 1000

    /** A frame's duration at the edited video's rate. */
    private val frameNanos = NANOS_PER_SECOND / plan.framesPerSecond

    /** The parts' decoders, open while they're needed. */
    private val sources = arrayOfNulls<PartSource>(plan.parts.size)

    /** Which parts the video, and the sound, are done with. */
    private val videoDone = BooleanArray(plan.parts.size)
    private val soundDone = BooleanArray(plan.parts.size)

    /** Writes the edited video to [path], handing [progress] each step. */
    suspend fun run(path: String, progress: (Float) -> Unit) {
        val pipeline = runtime.pipeline(encoderDescription())
        val music = plan.music?.let { LoopSource(runtime, it) }
        val replacement = plan.replacement?.let { LoopSource(runtime, it) }
        try {
            pipeline.set("file", "location", path)
            val bitRate = Recording.defaultBitRate(plan.width, plan.height, plan.framesPerSecond.toDouble(), encoder.codec)
            for ((property, value) in Recording.encoderSettings(encoder.element, bitRate, plan.framesPerSecond.toDouble())) {
                pipeline.set("enc", property, value)
            }
            if (!pipeline.play()) fail(pipeline, "The encoder wouldn't start")
            val video = pipeline.appSource("video")
            val sound = if (audioEncoder != null) pipeline.appSource("audio") else null
            val mixer = sound?.let { SoundMixer(replacement, music) }
            var videoNanos = 0L
            var soundNanos = if (sound == null) Long.MAX_VALUE else 0L
            var lastFrame = Long.MIN_VALUE
            val frames = FrameWalker()
            while (videoNanos < Long.MAX_VALUE || soundNanos < Long.MAX_VALUE) {
                currentCoroutineContext().ensureActive()
                checkEncoder(pipeline)
                if (videoNanos <= soundNanos) {
                    val frame = frames.next()
                    if (frame == null) {
                        video.endOfStream()
                        videoNanos = Long.MAX_VALUE
                        continue
                    }
                    videoNanos = frame.nanos
                    if (frame.nanos < lastFrame + frameNanos - frameNanos / 4) {
                        frame.close()
                        continue
                    }
                    lastFrame = frame.nanos
                    val duration = (frameNanos * max(1.0, 1.0 / plan.timeline.speed)).roundToLong()
                    val result = frame.pushTo(pipeline, video, duration)
                    if (result != GstConstants.FLOW_OK) fail(pipeline, "The encoder refused a frame ($result)")
                } else {
                    val chunk = mixer!!.next()
                    if (chunk == null) {
                        sound!!.endOfStream()
                        soundNanos = Long.MAX_VALUE
                        continue
                    }
                    soundNanos = chunk.endNanos
                    if (chunk.samples.isNotEmpty()) {
                        val result = sound!!.push(chunk.samples.size * 2L, chunk.ptsNanos, chunk.durationNanos) { pointer ->
                            pointer.write(0, chunk.samples, 0, chunk.samples.size)
                        }
                        if (result != GstConstants.FLOW_OK) fail(pipeline, "The encoder refused sound ($result)")
                    }
                }
                val done = min(videoNanos, soundNanos).coerceAtMost(totalNanos)
                if (totalNanos > 0) progress(done.toFloat() / totalNanos)
            }
            waiting@ while (true) {
                currentCoroutineContext().ensureActive()
                when (val end = pipeline.awaitEnd(END_POLL_NANOS)) {
                    PipelineEnd.EndOfStream -> break@waiting
                    is PipelineEnd.Failed -> throw IOException(end.message)
                    PipelineEnd.TimedOut -> continue@waiting
                }
            }
        } finally {
            sources.indices.forEach(::closePart)
            music?.close()
            replacement?.close()
            pipeline.close()
        }
        // mp4mux writes nothing about the encoder's priming, so the file says it as Apple's and
        // Android's encoders do, and every player skips it.
        if (audioEncoder != null) {
            Mp4Priming.mark(path, EncoderCatalog.aacPrimingSamples(audioEncoder).toLong(), plan.timeline.lengthUs)
        }
    }

    /** The encoding pipeline: frames and sound in, an MP4 file out. */
    private fun encoderDescription(): String {
        val queue = "queue max-size-buffers=0 max-size-bytes=0 max-size-time=$MUX_QUEUE_NANOS"
        val videoCaps = "video/x-raw,format=I420,width=${plan.width},height=${plan.height}," +
            "framerate=${plan.framesPerSecond}/1,pixel-aspect-ratio=1/1"
        val video = "mp4mux name=mux ! filesink name=file " +
            "appsrc name=video format=time block=true max-time=$APPSRC_NANOS caps=\"$videoCaps\" ! queue ! videoconvert ! " +
            "${encoder.element} name=enc ! ${encoder.codec.parser} ! ${encoder.codec.muxCaps} ! $queue ! mux.video_0"
        if (audioEncoder == null) return video
        return "$video appsrc name=audio format=time block=true max-time=$APPSRC_NANOS caps=\"$SOUND_CAPS\" ! queue ! " +
            "audioconvert ! audioresample ! " +
            "$audioEncoder ! aacparse ! $queue ! mux.audio_0"
    }

    /** Throws the encoder's error, if it has one. */
    private fun checkEncoder(pipeline: MediaPipeline) {
        when (val end = pipeline.awaitEnd(0)) {
            is PipelineEnd.Failed -> throw IOException(end.message)
            PipelineEnd.EndOfStream -> throw IOException("The encoder ended early")
            PipelineEnd.TimedOut -> Unit
        }
    }

    private fun fail(pipeline: MediaPipeline, why: String): Nothing {
        val end = pipeline.awaitEnd(ERROR_WAIT_NANOS)
        throw IOException(if (end is PipelineEnd.Failed) end.message else why)
    }

    /** Part [index]'s decoder, opened on first use. */
    private fun part(index: Int): PartSource =
        sources[index] ?: PartSource(runtime, plan, plan.parts[index]).also { sources[index] = it }

    /** Closes part [index]'s decoder once neither the video nor the sound needs it. */
    private fun release(index: Int) {
        if (videoDone[index] && (soundDone[index] || !plan.parts[index].sound || audioEncoder == null)) closePart(index)
    }

    private fun closePart(index: Int) {
        sources[index]?.close()
        sources[index] = null
    }

    /** A frame on its way to the encoder. */
    private interface OutFrame {
        /** When it shows in the edited video. */
        val nanos: Long

        /** Hands it to [source] to show for [duration], and lets it go. */
        fun pushTo(pipeline: MediaPipeline, source: AppSource, duration: Long): Int

        /** Lets it go unshown. */
        fun close()
    }

    /** A decoded frame passed on as it is. */
    private inner class PassedFrame(override val nanos: Long, private val sample: MediaSample) : OutFrame {
        override fun pushTo(pipeline: MediaPipeline, source: AppSource, duration: Long): Int =
            try {
                runtime.pushRestamped(pipeline, "video", sample, nanos, duration)
            } finally {
                sample.close()
            }

        override fun close() = sample.close()
    }

    /** Two frames mixed, [weight] of the second, in a crossfade. */
    private inner class MixedFrame(override val nanos: Long, private val pixels: ByteArray) : OutFrame {
        override fun pushTo(pipeline: MediaPipeline, source: AppSource, duration: Long): Int =
            source.push(pixels.size.toLong(), nanos, duration) { it.write(0, pixels, 0, pixels.size) }

        override fun close() = Unit
    }

    /** Walks the parts' frames in the order they show, mixing the two at each crossfade. */
    private inner class FrameWalker {
        /** The part playing, or the one fading out. */
        private var current = 0

        /** In a crossfade, the last frame of the part fading out, held for each of the next's. */
        private var held: DecodedFrame? = null

        /** Whether the walk is in a crossfade, from [current] into the next. */
        private var fading = false

        /** The next frame, or null after the last. */
        fun next(): OutFrame? {
            while (current < plan.parts.size) {
                val placed = plan.parts[current].placed
                if (!fading) {
                    val frame = part(current).nextFrame()
                    if (frame == null) {
                        finishVideo(current)
                        current++
                        continue
                    }
                    val nanos = placed.outputStartUs * 1000 + frame.runningNanos
                    val next = plan.parts.getOrNull(current + 1)?.placed
                    if (plan.timeline.crossfadeUs > 0 && next != null && nanos >= next.outputStartUs * 1000) {
                        held = frame
                        fading = true
                        continue
                    }
                    return PassedFrame(nanos, frame.sample)
                }
                val incoming = current + 1
                val incomingPlaced = plan.parts[incoming].placed
                val frame = part(incoming).nextFrame()
                if (frame == null) {
                    // The incoming part ended inside the fade; what's left of the one fading out is
                    // passed over, as it would have faded to nothing.
                    held?.sample?.close()
                    held = null
                    finishVideo(current)
                    finishVideo(incoming)
                    fading = false
                    current = incoming + 1
                    continue
                }
                val nanos = incomingPlaced.outputStartUs * 1000 + frame.runningNanos
                val outgoing = part(current)
                while (true) {
                    val peeked = outgoing.peekFrame() ?: break
                    if (placed.outputStartUs * 1000 + peeked.runningNanos > nanos) break
                    held?.sample?.close()
                    held = outgoing.nextFrame()
                }
                if (outgoing.peekFrame() == null) {
                    // The part fading out has shown its last frame: the fade is over.
                    held?.sample?.close()
                    held = null
                    finishVideo(current)
                    fading = false
                    current = incoming
                    return PassedFrame(nanos, frame.sample)
                }
                val weight = ((nanos - incomingPlaced.outputStartUs * 1000).toDouble() / (plan.timeline.crossfadeUs * 1000))
                    .coerceIn(0.0, 1.0)
                val mixed = mix(held!!.sample, frame.sample, weight)
                frame.sample.close()
                return MixedFrame(nanos, mixed)
            }
            return null
        }

        private fun finishVideo(index: Int) {
            videoDone[index] = true
            release(index)
        }
    }

    /** [weight] of [into] over [from], byte for byte: both are frames of one size and layout. */
    private fun mix(from: MediaSample, into: MediaSample, weight: Double): ByteArray {
        val a = from.read { data, size -> data.getByteArray(0, size.toInt()) }
        val b = into.read { data, size -> data.getByteArray(0, size.toInt()) }
        val w = (weight * 256).roundToInt()
        val count = min(a.size, b.size)
        for (i in 0 until count) {
            val x = a[i].toInt() and 0xFF
            val y = b[i].toInt() and 0xFF
            b[i] = ((x * (256 - w) + y * w + 128) shr 8).toByte()
        }
        return b
    }

    /** Why a part's puller stopped early, queued in place of what it pulls. */
    private class PullFailure(
        /** What it threw. */
        val cause: Throwable,
    )

    /** A chunk of the edited video's sound. */
    private class SoundChunk(
        /** Where it starts in the edited video. */
        val ptsNanos: Long,
        /** How long it lasts. */
        val durationNanos: Long,
        /** Where it ends in the edited video. */
        val endNanos: Long,
        /** Its 16-bit stereo samples. */
        val samples: ShortArray,
    )

    /**
     * Mixes the edited video's sound a chunk at a time: each part's recorded sound where it plays,
     * faded in and out at crossfades, or the replacement, with the music under it.
     */
    private inner class SoundMixer(
        /** The sound that replaces the recorded sound, or null. */
        private val replacement: LoopSource?,
        /** The music, or null. */
        private val music: LoopSource?,
    ) {
        /** The edited video's sound frames in all. */
        private val total = (totalNanos * SAMPLE_RATE / NANOS_PER_SECOND)

        /** The next sound frame to mix. */
        private var position = 0L

        fun next(): SoundChunk? {
            if (position >= total) {
                plan.parts.indices.forEach { soundDone[it] = true; release(it) }
                return null
            }
            val count = min(CHUNK_FRAMES.toLong(), total - position).toInt()
            val mix = IntArray(count * CHANNELS)
            replacement?.addTo(mix, 1f)
            music?.addTo(mix, plan.musicVolume)
            val start = position
            val end = position + count
            for ((i, part) in plan.parts.withIndex()) {
                if (!part.sound || soundDone[i]) continue
                val first = part.placed.outputStartUs * SAMPLE_RATE / 1_000_000
                val last = (part.placed.outputStartUs + part.placed.lengthUs) * SAMPLE_RATE / 1_000_000
                if (first >= end) continue
                if (last <= start) {
                    soundDone[i] = true
                    release(i)
                    continue
                }
                part(i).addSound(mix, start, first, last, gain(i, first, last))
            }
            position = end
            val samples = ShortArray(mix.size) { mix[it].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort() }
            return SoundChunk(
                start * NANOS_PER_SECOND / SAMPLE_RATE, count * NANOS_PER_SECOND / SAMPLE_RATE,
                end * NANOS_PER_SECOND / SAMPLE_RATE, samples,
            )
        }

        /** Part [index]'s loudness at each sound frame from [first] to [last]: faded in and out at crossfades. */
        private fun gain(index: Int, first: Long, last: Long): (Long) -> Float {
            val fade = plan.timeline.crossfadeUs * SAMPLE_RATE / 1_000_000
            if (fade <= 0) return { 1f }
            val fadesIn = index > 0
            val fadesOut = index < plan.parts.size - 1
            return { frame ->
                var gain = 1f
                if (fadesIn) gain = min(gain, ((frame - first).toFloat() / fade).coerceIn(0f, 1f))
                if (fadesOut) gain = min(gain, ((last - frame).toFloat() / fade).coerceIn(0f, 1f))
                gain
            }
        }
    }

    /** A decoded frame and where it plays in its part. */
    private class DecodedFrame(
        /** The frame. */
        val sample: MediaSample,
        /** Its running time from the part's start, at the edit's speed. */
        val runningNanos: Long,
    )

    /** Decoded sound and where it plays in its part. */
    private class DecodedSound(
        /** Its 16-bit stereo samples. */
        val samples: ShortArray,
        /** Its running time from the part's start, at the edit's speed. */
        val runningNanos: Long,
    )

    /**
     * One recording's part, decoded by a pipeline of its own: its frames turned, cropped and sized
     * to the edited video's, and its sound at 48 kHz stereo, both at the edit's speed, pulled by a
     * thread each into queues the transcoder takes from.
     */
    private class PartSource(
        private val runtime: MediaRuntime,
        plan: TranscodePlan,
        private val part: TranscodePlan.PartPlan,
    ) : AutoCloseable {
        /** The pipeline. */
        private val pipeline: MediaPipeline

        /** The frames pulled and not yet taken, with [END] after the last. */
        private val frames = LinkedBlockingQueue<Any>(FRAME_QUEUE)

        /** The sound pulled and not yet taken, with [END] after the last. */
        private val sounds = LinkedBlockingQueue<Any>(SOUND_QUEUE)

        /** A frame taken from [frames] and not yet handed out, or [END] once the last has been. */
        private var peeked: Any? = null

        /** The sound taken from [sounds] and not yet mixed, and the sound frame it starts at. */
        private var pendingSound: ShortArray? = null
        private var pendingAt = 0L

        /** Whether the last sound has been taken. */
        private var soundEnded = false

        /** The sound frame just after the last sound taken, or null before the first. */
        private var soundNext: Long? = null

        /** Whether [close] has asked the threads to stop. */
        @Volatile
        private var stopping = false

        /** The threads pulling from the appsinks. */
        private val pullers = mutableListOf<Thread>()

        /** The sound frame in the edited video that the part's sound starts at. */
        private val soundStart = part.placed.outputStartUs * SAMPLE_RATE / 1_000_000 + tempoLead(plan.timeline.speed)

        init {
            val crop = part.crop
            val video = "d. ! video/x-raw(ANY) ! queue ! videoconvert ! videoflip video-direction=${part.direction} ! " +
                "videocrop left=${crop[0]} top=${crop[1]} right=${crop[2]} bottom=${crop[3]} ! videoscale ! videoconvert ! " +
                "video/x-raw,format=I420,width=${plan.width},height=${plan.height},pixel-aspect-ratio=1/1 ! " +
                "appsink name=video sync=false max-buffers=$FRAME_QUEUE enable-last-sample=false"
            val tempo = if (plan.timeline.speed != 1.0) "scaletempo stride=$TEMPO_STRIDE_MS search=$TEMPO_SEARCH_MS ! audioconvert ! audioresample ! " else ""
            val sound = if (part.sound) {
                " d. ! audio/x-raw(ANY) ! queue ! audioconvert ! audioresample ! $tempo$SOUND_CAPS ! " +
                    "appsink name=audio sync=false max-buffers=$SOUND_QUEUE enable-last-sample=false"
            } else {
                ""
            }
            val streams = if (part.sound) "video/x-raw(ANY);audio/x-raw(ANY)" else "video/x-raw(ANY)"
            pipeline = runtime.pipeline(
                "filesrc name=src ! decodebin name=d caps=\"$streams\" expose-all-streams=false $video$sound",
            )
            try {
                pipeline.set("src", "location", part.path)
                val placed = part.placed
                if (!runtime.seek(pipeline, plan.timeline.speed, placed.startUs * 1000, placed.endUs * 1000, PREROLL_NANOS)) {
                    val end = pipeline.awaitEnd(0)
                    throw IOException(if (end is PipelineEnd.Failed) end.message else "Can't seek ${part.path}")
                }
                if (!pipeline.play()) throw IOException("Can't decode ${part.path}")
                pullers += puller("video", frames) { sample ->
                    DecodedFrame(sample, runtime.runningTimeOf(sample))
                }
                if (part.sound) {
                    pullers += puller("audio", sounds) { sample ->
                        val running = runtime.runningTimeOf(sample)
                        val samples = runtime.shortsOf(sample)
                        sample.close()
                        DecodedSound(samples, running)
                    }
                }
            } catch (e: Throwable) {
                close()
                throw e
            }
        }

        /** A thread that pulls [sink]'s samples into [queue], each made into what [make] gives. */
        private fun puller(sink: String, queue: LinkedBlockingQueue<Any>, make: (MediaSample) -> Any): Thread =
            Thread({
                try {
                    val appSink = pipeline.appSink(sink)
                    while (!stopping) {
                        val sample = appSink.pull(PULL_NANOS)
                        if (sample == null) {
                            if (runtime.isEndOfStream(pipeline, sink)) break
                            continue
                        }
                        val item = make(sample)
                        while (!stopping && !queue.offer(item, PULL_NANOS, TimeUnit.NANOSECONDS)) Unit
                        if (stopping && item is DecodedFrame) item.sample.close()
                    }
                } catch (e: IllegalStateException) {
                    // The pipeline closed under it: the part is being let go.
                } catch (e: InterruptedException) {
                    return@Thread
                } catch (e: Throwable) {
                    // The export fails with it, rather than waiting for what won't come.
                    if (!stopping) queue.put(PullFailure(e))
                    return@Thread
                }
                if (!stopping) queue.put(END)
            }, "video-edit-$sink").apply {
                isDaemon = true
                start()
            }

        /** The next frame without taking it, or null after the last. */
        fun peekFrame(): DecodedFrame? {
            if (peeked == null) peeked = take(frames)
            return peeked as? DecodedFrame
        }

        /** The next frame, or null after the last. */
        fun nextFrame(): DecodedFrame? {
            val frame = peekFrame()
            if (frame != null) peeked = null
            return frame
        }

        /**
         * Adds this part's sound from sound frame [start] of the edited video to [mix], which
         * holds as many frames as follow it, each [gain] as loud. Its sound plays from [first] to
         * [last]; what it lacks there is silence.
         */
        fun addSound(mix: IntArray, start: Long, first: Long, last: Long, gain: (Long) -> Float) {
            val frames = mix.size / CHANNELS
            var cursor = start
            val end = start + frames
            while (cursor < end) {
                if (pendingSound == null) {
                    if (soundEnded) return
                    when (val item = take(sounds)) {
                        is DecodedSound -> {
                            pendingSound = item.samples
                            // Decoded sound runs on without a break, so a buffer whose running time
                            // is a little off where the last one ended follows straight on.
                            val at = soundStart + item.runningNanos * SAMPLE_RATE / NANOS_PER_SECOND
                            val next = soundNext
                            pendingAt = if (next != null && abs(at - next) < RESYNC_FRAMES) next else at
                            soundNext = pendingAt + item.samples.size / CHANNELS
                        }
                        else -> {
                            soundEnded = true
                            return
                        }
                    }
                }
                val pending = pendingSound!!
                val pendingFrames = pending.size / CHANNELS
                val pendingEnd = pendingAt + pendingFrames
                if (pendingEnd <= cursor) {
                    pendingSound = null
                    continue
                }
                if (pendingAt > cursor) {
                    // A gap before it: silence until it starts.
                    cursor = min(pendingAt, end)
                    continue
                }
                val from = (cursor - pendingAt).toInt()
                val count = min(pendingEnd, end) - cursor
                for (i in 0 until count.toInt()) {
                    val frame = cursor + i
                    if (frame < first || frame >= last) continue
                    val level = gain(frame)
                    for (c in 0 until CHANNELS) {
                        mix[((frame - start) * CHANNELS).toInt() + c] += (pending[(from + i) * CHANNELS + c] * level).roundToInt()
                    }
                }
                cursor += count
                if (cursor >= pendingEnd) pendingSound = null
            }
        }

        /** The next item of [queue], watching the pipeline for a failure while it waits. */
        private fun take(queue: LinkedBlockingQueue<Any>): Any {
            while (true) {
                queue.poll(PULL_NANOS, TimeUnit.NANOSECONDS)?.let { item ->
                    if (item is PullFailure) throw IOException("Can't decode ${part.path}", item.cause)
                    return item
                }
                when (val end = pipeline.awaitEnd(0)) {
                    is PipelineEnd.Failed -> throw IOException("Can't decode ${part.path}: ${end.message}")
                    else -> Unit
                }
            }
        }

        override fun close() {
            stopping = true
            pullers.forEach { it.join(JOIN_MILLIS) }
            for (queue in listOf(frames, sounds)) {
                generateSequence { queue.poll() }.forEach { (it as? DecodedFrame)?.sample?.close() }
            }
            (peeked as? DecodedFrame)?.sample?.close()
            peeked = null
            pipeline.close()
        }
    }

    /**
     * A sound file played from its start and again each time it ends, decoded a pass at a time by
     * a pipeline of its own.
     */
    private class LoopSource(
        private val runtime: MediaRuntime,
        private val path: String,
    ) : AutoCloseable {
        /** This pass's pipeline, or null between passes. */
        private var pipeline: MediaPipeline? = null

        /** Samples decoded and not yet added. */
        private var pending = ShortArray(0)

        /** Where [pending] has been added up to. */
        private var offset = 0

        /** Whether the last pass gave no sound at all, so it's silence from then on. */
        private var silent = false

        /** Whether this pass has given any sound. */
        private var passHasSound = false

        /** Adds the next [mix]'s worth of the sound to [mix], [volume] as loud. */
        fun addTo(mix: IntArray, volume: Float) {
            var at = 0
            while (at < mix.size && !silent) {
                if (offset >= pending.size) {
                    if (!fill()) continue
                }
                val count = min(mix.size - at, pending.size - offset)
                for (i in 0 until count) mix[at + i] += (pending[offset + i] * volume).roundToInt()
                at += count
                offset += count
            }
        }

        /** Decodes more; false where a pass ended and the next must start. */
        private fun fill(): Boolean {
            val current = pipeline ?: start()
            val sink = current.appSink("audio")
            while (true) {
                val sample = sink.pull(PULL_NANOS)
                if (sample != null) {
                    pending = sample.use { runtime.shortsOf(it) }
                    offset = 0
                    passHasSound = passHasSound || pending.isNotEmpty()
                    return true
                }
                if (runtime.isEndOfStream(current, "audio")) break
                val end = current.awaitEnd(0)
                if (end is PipelineEnd.Failed) throw IOException("Can't decode $path: ${end.message}")
            }
            current.close()
            pipeline = null
            if (!passHasSound) silent = true
            return false
        }

        private fun start(): MediaPipeline {
            passHasSound = false
            val started = runtime.pipeline(
                "filesrc name=src ! decodebin caps=\"audio/x-raw(ANY)\" expose-all-streams=false ! audioconvert ! " +
                    "audioresample ! $SOUND_CAPS ! appsink name=audio sync=false max-buffers=$SOUND_QUEUE",
            )
            started.set("src", "location", path)
            if (!started.play()) {
                started.close()
                throw IOException("Can't decode $path")
            }
            pipeline = started
            return started
        }

        override fun close() {
            pipeline?.close()
            pipeline = null
        }
    }

    private companion object {
        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000L

        /** The edited video's sound: 48 kHz, 16-bit, stereo. */
        const val SAMPLE_RATE = 48_000L

        /** Its channels. */
        const val CHANNELS = 2

        /** Its caps. */
        const val SOUND_CAPS = "audio/x-raw,format=S16LE,layout=interleaved,rate=48000,channels=2"

        /** The sound frames mixed at a time. */
        const val CHUNK_FRAMES = 1024

        /** Frames a part decodes ahead of the encoder. */
        const val FRAME_QUEUE = 4

        /** Sound buffers a part decodes ahead. */
        const val SOUND_QUEUE = 64

        /** How far a sound buffer's running time may be off the last's end and still follow on: 40 ms. */
        const val RESYNC_FRAMES = 1920L

        /** How long a pull waits before looking again. */
        const val PULL_NANOS = 50_000_000L

        /** How long a part's pipeline may take to start. */
        const val PREROLL_NANOS = 10_000_000_000L

        /** How long the transcoder waits for the encoder's end at a time. */
        const val END_POLL_NANOS = 100_000_000L

        /** How long a failure's message may take to arrive. */
        const val ERROR_WAIT_NANOS = 1_000_000_000L

        /** How long closing waits for a puller to stop. */
        const val JOIN_MILLIS = 2_000L

        /** How much an appsrc holds before a push waits for the encoder. */
        const val APPSRC_NANOS = 500_000_000L

        /** How much the muxer may queue. */
        const val MUX_QUEUE_NANOS = 5_000_000_000L

        /** What a queue holds after the last item. */
        val END = Any()
    }
}

/**
 * How many sound frames later a part slowed to [speed] is placed. scaletempo plays a stride of
 * its input for each stride out but moves on by only [speed] of one, and starts each a little
 * past where it moved to, so a sound is heard early: by up to a stride over the speed. This is
 * that lead on average, which leaves a slowed sound within half a stride of its frames.
 */
private fun tempoLead(speed: Double): Long {
    if (speed >= 1.0) return 0
    val stride = TEMPO_STRIDE_MS.toDouble()
    val leadMs = stride * (1 - speed) * (1 / speed - 0.5) + TEMPO_SEARCH_MS / 2.0 / speed
    return (leadMs * 48_000 / 1000).roundToLong()
}

/**
 * The milliseconds of sound scaletempo plays at a time. Its default of 30 makes a slowed sound
 * vary in time by more; 20 still holds two periods of a voice at 100 Hz.
 */
private const val TEMPO_STRIDE_MS = 20

/** The milliseconds scaletempo searches for the best place to join strides: a low voice's period. */
private const val TEMPO_SEARCH_MS = 10

/**
 * [sample]'s 16-bit samples. An empty buffer, as scaletempo sometimes hands on, maps to no
 * address at all, so it's read as none.
 */
private fun MediaRuntime.shortsOf(sample: MediaSample): ShortArray =
    if (bytesOf(sample) == 0L) ShortArray(0) else sample.read { data, size -> data.getShortArray(0, (size / 2).toInt()) }
