package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.Mp4Info
import com.xlythe.camera.compose.Mp4Priming
import com.xlythe.camera.compose.VideoCodec
import com.xlythe.camera.compose.VideoGeometry
import com.xlythe.camera.compose.VideoJob
import com.xlythe.camera.compose.VideoTimeline
import com.xlythe.camera.compose.platformFileSystem
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.FileHandle
import okio.IOException
import okio.Path.Companion.toPath
import kotlin.js.Promise
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** A canvas an export draws each edited frame on, for the encoder. */
internal external interface ComposerJs : JsAny

/** A [width] x [height] canvas, black, to draw edited frames on. */
internal fun newComposer(width: Int, height: Int): ComposerJs = js("""
    (function () {
        var canvas = typeof OffscreenCanvas !== 'undefined' ? new OffscreenCanvas(width, height)
            : Object.assign(document.createElement('canvas'), { width: width, height: height });
        return { canvas: canvas, context: canvas.getContext('2d', { alpha: false }), width: width, height: height };
    })()
""")

/**
 * Draws [frame], [storedWidth] x [storedHeight] as stored, turned [turn] degrees clockwise and
 * cropped by ([left], [top], [right], [bottom]) pixels of the turned frame, fitted inside
 * [composer]'s canvas, [alpha] opaque; the canvas is blackened first where [clear].
 */
internal fun composeFrame(
    composer: ComposerJs, frame: FrameJs, storedWidth: Int, storedHeight: Int, turn: Int,
    left: Int, top: Int, right: Int, bottom: Int, alpha: Double, clear: Boolean,
): Unit = js("""
    (function () {
        var c = composer.context;
        var W = composer.width, H = composer.height;
        c.setTransform(1, 0, 0, 1, 0, 0);
        c.globalAlpha = 1;
        if (clear) { c.fillStyle = '#000'; c.fillRect(0, 0, W, H); }
        var turnedW = turn % 180 === 0 ? storedWidth : storedHeight;
        var turnedH = turn % 180 === 0 ? storedHeight : storedWidth;
        var cw = turnedW - left - right, ch = turnedH - top - bottom;
        var s = Math.min(W / cw, H / ch);
        var dw = cw * s, dh = ch * s, dx = (W - dw) / 2, dy = (H - dh) / 2;
        // From the stored frame to the turned one, then cropped and fitted onto the canvas.
        var m = { 0: [1, 0, 0, 1, 0, 0], 90: [0, 1, -1, 0, storedHeight, 0],
            180: [-1, 0, 0, -1, storedWidth, storedHeight], 270: [0, -1, 1, 0, 0, storedWidth] }[turn];
        c.save();
        c.beginPath();
        c.rect(dx, dy, dw, dh);
        c.clip();
        c.setTransform(s * m[0], s * m[1], s * m[2], s * m[3], s * m[4] + dx - left * s, s * m[5] + dy - top * s);
        c.globalAlpha = alpha;
        c.drawImage(frame, 0, 0, storedWidth, storedHeight);
        c.restore();
    })()
""")

/**
 * Encodes what's on [composer]'s canvas as a frame shown [timestampUs] after the start for
 * [durationUs], a key frame where [key]: taken from the canvas at once, as an image of its own,
 * since a frame made from a canvas may be read only once the canvas has been drawn on again.
 */
internal fun encodeComposed(encoder: EncoderJs, composer: ComposerJs, timestampUs: Double, durationUs: Double, key: Boolean): Unit = js("""
    (function () {
        var video = encoder.video;
        if (!video || video.state !== 'configured') return;
        var canvas = composer.canvas;
        var image = canvas.transferToImageBitmap ? canvas.transferToImageBitmap() : canvas;
        var options = { timestamp: Math.round(timestampUs) };
        if (durationUs > 0) options.duration = Math.round(durationUs);
        var frame = new VideoFrame(image, options);
        video.encode(frame, { keyFrame: key });
        frame.close();
        if (image !== canvas) image.close();
    })()
""")

/** Resolves once [encoder]'s video encoder holds at most [most] frames. */
internal fun encoderRoom(encoder: EncoderJs, most: Int): Promise<JsAny?> = js("""
    new Promise(function (resolve) {
        (function check() {
            var v = encoder.video;
            if (!v || v.state !== 'configured' || v.encodeQueueSize <= most || encoder.failed) resolve(null);
            else setTimeout(check, 1);
        })();
    })
""")

/** Whether either of [encoder]'s encoders has failed. */
internal fun encoderFailed(encoder: EncoderJs): Boolean = js("encoder.failed === true")

/**
 * One export in the browser: each recording's part decoded by WebCodecs, turned, cropped, sized
 * and retimed on a canvas, crossfades mixed there, the sound decoded, cut, stretched to the speed
 * at its own pitch and mixed here, and both encoded by WebCodecs into an MP4 at [path].
 */
internal class WebVideoExport(
    /** The export. */
    private val job: VideoJob,
    /** Where it's written. */
    private val path: String,
) {
    /** Each recording's file, as WebCodecs reads it. */
    private val files = job.recordings.map { Mp4Samples.read(it.path) ?: throw MediaException(MediaFailure.NotImplemented) }

    /** Each recording's movie, as every platform reads it. */
    private val infos = job.recordings.map { Mp4Info.read(it.path) ?: throw MediaException(MediaFailure.NotImplemented) }

    /** Where each part plays. */
    private val timeline = VideoTimeline.of(job, infos.map { VideoGeometry.playLengthUs(it) })

    /** The size, and each part's turn and crop. */
    private val geometry = VideoGeometry.of(job.edits, infos.map { it.video ?: throw MediaException(MediaFailure.NotImplemented) })

    /** The edited video's rate at most: the first recording's. */
    private val framesPerSecond = VideoGeometry.framesPerSecond(infos.first().video!!)

    /** A frame's duration at that rate, in microseconds. */
    private val frameUs = 1_000_000L / framesPerSecond

    /** Which parts' recorded sound is heard. */
    private val heard = files.map { job.edits.sound.keepsRecorded && it.audio != null }

    /** Whether the edited video has sound. */
    private val hasSound = job.replacement != null || job.music != null || heard.any { it }

    /** The sound's channels: as many as its sources have, up to two. */
    private var channels = 1

    /** The parts' decoders, open while they're needed. */
    private val videos = arrayOfNulls<PartVideo>(files.size)
    private val sounds = arrayOfNulls<PartSound>(files.size)

    /** Writes the edited video, handing [progress] each step. */
    suspend fun run(progress: (Float) -> Unit) {
        for (file in files) {
            val video = file.video ?: throw MediaException(MediaFailure.NotImplemented)
            if (!decodable(video.codec, video.description?.toBytesJs(), true, video.width, video.height, 0, 0).await<JsBoolean>().toBoolean()) {
                throw MediaException(MediaFailure.NotImplemented)
            }
        }
        val replacement = job.replacement?.let { LoopSound.of(it) }
        val music = job.music?.let { LoopSound.of(it) }
        channels = (files.filterIndexed { i, _ -> heard[i] }.map { it.audio!!.channels } +
            listOfNotNull(replacement?.channels, music?.channels)).maxOrNull()?.coerceIn(1, 2) ?: 1
        val width = geometry.width
        val height = geometry.height
        val videoCodec = encodableVideo(width, height, framesPerSecond.toDouble(), job.codec == VideoCodec.HEVC)
            .await<JsString>().toString().ifEmpty { throw MediaException(MediaFailure.NotImplemented) }
        val audioCodec = if (hasSound) {
            encodableAudio(SOUND_RATE, channels).await<JsString>().toString().ifEmpty { throw MediaException(MediaFailure.NotImplemented) }
        } else {
            ""
        }
        val writer = Mp4Writer(path, null)
        var failed = false
        val sink = EncodedSink(writer, videoCodec, audioCodec, failed = { failed = true }) {}
        val encoder = newEncoder(
            videoCodec, width, height, framesPerSecond.toDouble(), bitRate(width, height),
            audioCodec, SOUND_RATE, channels,
            sample = sink::sample, config = sink::config, failed = { failed = true },
        )
        val composer = newComposer(width, height)
        val total = timeline.lengthUs
        try {
            val frames = FrameWalker()
            val mixer = if (hasSound) SoundMixer(replacement, music) else null
            var videoUs = 0L
            var soundUs = if (mixer == null) Long.MAX_VALUE else 0L
            var lastFrame = Long.MIN_VALUE
            var count = 0
            val duration = (frameUs * max(1.0, 1.0 / timeline.speed)).roundToLong()
            while (videoUs < Long.MAX_VALUE || soundUs < Long.MAX_VALUE) {
                currentCoroutineContext().ensureActive()
                if (failed || encoderFailed(encoder)) throw IOException("The encoder failed")
                if (videoUs <= soundUs) {
                    val frame = frames.next()
                    if (frame == null) {
                        videoUs = Long.MAX_VALUE
                        continue
                    }
                    videoUs = frame.us
                    if (frame.us < lastFrame + frameUs - frameUs / 4) {
                        frame.close()
                        continue
                    }
                    lastFrame = frame.us
                    encoderRoom(encoder, ENCODER_AHEAD).await<JsAny?>()
                    frame.draw(composer)
                    encodeComposed(encoder, composer, frame.us.toDouble(), duration.toDouble(), count++ % framesPerSecond == 0)
                } else {
                    val chunk = mixer!!.next()
                    if (chunk == null) {
                        soundUs = Long.MAX_VALUE
                        continue
                    }
                    soundUs = chunk.endUs
                    encodeSound(encoder, planar(chunk.samples).toBytesJs(), chunk.samples.size / channels, channels, SOUND_RATE, chunk.startUs.toDouble())
                }
                val done = min(videoUs, soundUs).coerceAtMost(total)
                if (total > 0) progress(done.toFloat() / total)
            }
            if (!finishEncoder(encoder).await<JsBoolean>().toBoolean() || failed) throw IOException("The encoder failed")
            if (!sink.finish()) throw IOException("The file couldn't be written")
            // The encoder's priming plays before the sound, so the file says to skip it.
            if (hasSound) Mp4Priming.mark(path, soundPriming(audioCodec, SOUND_RATE, channels), total)
        } catch (e: Throwable) {
            abandonEncoder(encoder)
            sink.abandon()
            throw e
        } finally {
            videos.indices.forEach(::closeVideo)
            sounds.indices.forEach(::closeSound)
        }
    }

    /** The encoder's bits a second for [width] x [height]: about a camera's for that size. */
    private fun bitRate(width: Int, height: Int): Int =
        (width.toLong() * height * framesPerSecond / 6).coerceIn(1_000_000L, 40_000_000L).toInt()

    /** [interleaved] sound in [channels], one channel after another. */
    private fun planar(interleaved: FloatArray): ByteArray {
        val frames = interleaved.size / channels
        val bytes = ByteArray(interleaved.size * 4)
        for (c in 0 until channels) {
            for (i in 0 until frames) {
                val bits = interleaved[i * channels + c].toRawBits()
                val at = (c * frames + i) * 4
                bytes[at] = bits.toByte()
                bytes[at + 1] = (bits shr 8).toByte()
                bytes[at + 2] = (bits shr 16).toByte()
                bytes[at + 3] = (bits shr 24).toByte()
            }
        }
        return bytes
    }

    private fun video(index: Int): PartVideo =
        videos[index] ?: PartVideo(index).also { videos[index] = it }

    private fun sound(index: Int): PartSound =
        sounds[index] ?: PartSound(index).also { sounds[index] = it }

    private fun closeVideo(index: Int) {
        videos[index]?.close()
        videos[index] = null
    }

    private fun closeSound(index: Int) {
        sounds[index]?.close()
        sounds[index] = null
    }

    /** A frame on its way to the encoder, shown at [us] in the edited video. */
    private abstract class OutFrame(val us: Long) {
        /** Draws it on [composer], and lets its frames go. */
        abstract fun draw(composer: ComposerJs)

        /** Lets its frames go undrawn. */
        abstract fun close()
    }

    /** A decoded frame and where it plays in its part. */
    private class Decoded(
        /** The frame. */
        val frame: FrameJs,
        /** Its time from the part's start in the edited video. */
        val runningUs: Long,
        /** Its part. */
        val part: Int,
    )

    /** Draws [decoded] onto [composer], [alpha] opaque, blackening it first where [clear]. */
    private fun drawPart(composer: ComposerJs, decoded: Decoded, alpha: Double, clear: Boolean) {
        val part = geometry.parts[decoded.part]
        composeFrame(
            composer, decoded.frame, part.storedWidth, part.storedHeight, part.turn,
            part.crop[0], part.crop[1], part.crop[2], part.crop[3], alpha, clear,
        )
    }

    /** One part's frame as it is. */
    private inner class PassedFrame(us: Long, private val decoded: Decoded) : OutFrame(us) {
        override fun draw(composer: ComposerJs) {
            drawPart(composer, decoded, 1.0, true)
            closeFrame(decoded.frame)
        }

        override fun close() = closeFrame(decoded.frame)
    }

    /** Two frames mixed in a crossfade: [weight] of [into] over [from]. */
    private inner class MixedFrame(
        us: Long,
        private val from: Decoded,
        private val into: Decoded,
        private val weight: Double,
    ) : OutFrame(us) {
        override fun draw(composer: ComposerJs) {
            drawPart(composer, from, 1.0, true)
            drawPart(composer, into, weight, false)
            closeFrame(into.frame)
        }

        override fun close() = closeFrame(into.frame)
    }

    /** Walks the parts' frames in the order they show, mixing the two at each crossfade. */
    private inner class FrameWalker {
        /** The part playing, or the one fading out. */
        private var current = 0

        /** In a crossfade, the last frame of the part fading out, held for each of the next's. */
        private var held: Decoded? = null

        /** Whether the walk is in a crossfade, from [current] into the next. */
        private var fading = false

        /** The next frame, or null after the last. */
        suspend fun next(): OutFrame? {
            val parts = timeline.parts
            while (current < parts.size) {
                val placed = parts[current]
                if (!fading) {
                    val frame = video(current).nextFrame()
                    if (frame == null) {
                        closeVideo(current)
                        current++
                        continue
                    }
                    val us = placed.outputStartUs + frame.runningUs
                    val next = parts.getOrNull(current + 1)
                    if (timeline.crossfadeUs > 0 && next != null && us >= next.outputStartUs) {
                        held = frame
                        fading = true
                        continue
                    }
                    return PassedFrame(us, frame)
                }
                val incoming = current + 1
                val incomingPlaced = parts[incoming]
                val frame = video(incoming).nextFrame()
                if (frame == null) {
                    // The incoming part ended inside the fade; what's left of the one fading out
                    // is passed over, as it would have faded to nothing.
                    held?.let { closeFrame(it.frame) }
                    held = null
                    closeVideo(current)
                    closeVideo(incoming)
                    fading = false
                    current = incoming + 1
                    continue
                }
                val us = incomingPlaced.outputStartUs + frame.runningUs
                val outgoing = video(current)
                while (true) {
                    val peeked = outgoing.peekFrame() ?: break
                    if (placed.outputStartUs + peeked.runningUs > us) break
                    held?.let { closeFrame(it.frame) }
                    held = outgoing.nextFrame()
                }
                if (outgoing.peekFrame() == null) {
                    // The part fading out has shown its last frame: the fade is over.
                    held?.let { closeFrame(it.frame) }
                    held = null
                    closeVideo(current)
                    fading = false
                    current = incoming
                    return PassedFrame(us, frame)
                }
                val weight = ((us - incomingPlaced.outputStartUs).toDouble() / timeline.crossfadeUs).coerceIn(0.0, 1.0)
                return MixedFrame(us, held!!, frame, weight)
            }
            return null
        }
    }

    /** Part [index]'s frames, decoded from the key frame before its start, kept from its start to its end. */
    private inner class PartVideo(private val index: Int) {
        private val track = files[index].video!!
        private val placed = timeline.parts[index]
        private val handle: FileHandle = platformFileSystem.openReadOnly(job.recordings[index].path.toPath())
        private val decoder = newDecoder(track.codec, track.description?.toBytesJs(), true, track.width, track.height, 0, 0)

        /** How long a frame lasts, for keeping the one that shows as the part starts. */
        private val frameUs = track.samples.firstOrNull()?.durationUs?.takeIf { it > 0 } ?: (1_000_000L / 30)

        /** The next sample to decode. */
        private var next = track.samples.indices.lastOrNull { track.samples[it].key && track.samples[it].presentationUs <= placed.startUs } ?: 0

        /** The decoder's frames, in the order they show. */
        private val ordered = OrderedFrames(decoder, ::feed)

        /** A frame looked at and not yet taken. */
        private var peeked: Decoded? = null

        /** Whether the part's frames have all been taken. */
        private var ended = false

        suspend fun peekFrame(): Decoded? = peeked ?: pull().also { peeked = it }

        suspend fun nextFrame(): Decoded? = (peeked ?: pull()).also { peeked = null }

        private suspend fun pull(): Decoded? {
            while (!ended) {
                val (pts, frame) = ordered.next() ?: run {
                    if (decoderFailed(decoder)) throw IOException("A recording couldn't be decoded")
                    ended = true
                    null
                } ?: break
                if (pts >= placed.endUs) {
                    closeFrame(frame)
                    ended = true
                    break
                }
                if (pts + frameUs <= placed.startUs) {
                    closeFrame(frame)
                    continue
                }
                val running = ((max(pts, placed.startUs) - placed.startUs) / timeline.speed).roundToLong()
                return Decoded(frame, running, index)
            }
            return null
        }

        /** Gives the decoder the next sample; false where there's none. */
        private fun feed(): Boolean {
            if (next >= track.samples.size) return false
            val sample = track.samples[next++]
            decodeSample(decoder, Mp4Samples.bytesOf(handle, sample).toBytesJs(), sample.presentationUs.toDouble(), sample.durationUs.toDouble(), sample.key)
            return true
        }

        fun close() {
            peeked?.let { closeFrame(it.frame) }
            peeked = null
            ordered.close()
            closeDecoder(decoder)
            handle.close()
        }
    }

    /**
     * Part [index]'s recorded sound: decoded from just before its start, cut to its part, at
     * 48 kHz in the export's channels, at the edit's speed.
     */
    private inner class PartSound(index: Int) {
        private val track = files[index].audio!!
        private val placed = timeline.parts[index]
        private val handle: FileHandle = platformFileSystem.openReadOnly(job.recordings[index].path.toPath())
        private val decoder = newDecoder(track.codec, track.description?.toBytesJs(), false, 0, 0, track.sampleRate, track.channels)
        private val stretch = TimeStretch(timeline.speed, channels)
        private var resampler: Resampler? = null

        /** The next sample to decode: one before the start's, so the first kept decodes whole. */
        private var next = maxOf(0, (track.samples.indexOfLast { it.presentationUs <= placed.startUs }) - 1)

        /** Where the kept sound has reached, in input samples at the decoded rate, or -1 before any. */
        private var reached = -1L

        /** Reads [count] frames of the part's sound into [into] from [offset], silence after its end. */
        suspend fun read(into: FloatArray, offset: Int, count: Int) {
            var filled = 0
            while (filled < count) {
                val got = stretch.pull(into, offset + filled, count - filled)
                filled += got
                if (filled >= count) break
                if (stretch.done || !decodeMore()) {
                    if (stretch.done) {
                        into.fill(0f, (offset + filled) * channels, (offset + count) * channels)
                        return
                    }
                }
            }
        }

        /** Decodes the next run into the stretcher; false where it ended it instead. */
        private suspend fun decodeMore(): Boolean {
            if (!awaitDecoded(decoder, ::feed)) {
                if (decoderFailed(decoder)) throw IOException("A recording's sound couldn't be decoded")
                resampler?.let { stretch.push(it.process(FloatArray(0))) }
                stretch.end()
                return false
            }
            val rate = soundRate(decoder)
            val timeUs = soundTimestamp(decoder)
            val samples = floatsOf(takeSound(decoder, channels).toByteArray())
            val frames = samples.size / channels
            val first = (timeUs * rate / 1_000_000).roundToLong()
            val start = (placed.startUs.toDouble() * rate / 1_000_000).roundToLong()
            val end = (placed.endUs.toDouble() * rate / 1_000_000).roundToLong()
            // Runs follow on: each starts where the last ended, unless it says it's later.
            val at = if (reached < 0) first else maxOf(first, reached)
            val from = (maxOf(at, start) - first).coerceIn(0, frames.toLong()).toInt()
            val to = (end - first).coerceIn(from.toLong(), frames.toLong()).toInt()
            if (to > from) {
                val resample = resampler ?: Resampler(rate, SOUND_RATE, channels).also { resampler = it }
                stretch.push(resample.process(samples.copyOfRange(from * channels, to * channels)))
            }
            reached = first + frames
            if (first + frames >= end) {
                stretch.end()
                return false
            }
            return true
        }

        /** Gives the decoder the next sample; false where there's none. */
        private fun feed(): Boolean {
            if (next >= track.samples.size) return false
            val sample = track.samples[next++]
            decodeSample(decoder, Mp4Samples.bytesOf(handle, sample).toBytesJs(), sample.presentationUs.toDouble(), sample.durationUs.toDouble(), true)
            return true
        }

        fun close() {
            closeDecoder(decoder)
            handle.close()
        }
    }

    /** A chunk of the edited video's sound, from [startUs] to [endUs], interleaved. */
    private class SoundChunk(val startUs: Long, val endUs: Long, val samples: FloatArray)

    /**
     * Mixes the edited video's sound a chunk at a time: each part's recorded sound where it plays,
     * faded in and out at crossfades, or the replacement, with the music under it.
     */
    private inner class SoundMixer(
        /** The sound that replaces the recorded sound, or null. */
        private val replacement: LoopSound?,
        /** The music, or null. */
        private val music: LoopSound?,
    ) {
        /** The edited video's sound frames in all. */
        private val total = timeline.lengthUs * SOUND_RATE / 1_000_000

        /** The next sound frame to mix. */
        private var position = 0L

        /** How far each part's sound has been read, in frames from its start. */
        private val read = LongArray(timeline.parts.size)

        /** Which parts' sound is done. */
        private val done = BooleanArray(timeline.parts.size)

        suspend fun next(): SoundChunk? {
            if (position >= total) return null
            val count = min(CHUNK_FRAMES.toLong(), total - position).toInt()
            val mix = FloatArray(count * channels)
            replacement?.addTo(mix, position, channels, 1f)
            music?.addTo(mix, position, channels, job.edits.sound.musicVolume)
            val start = position
            val end = position + count
            for ((i, placed) in timeline.parts.withIndex()) {
                if (!heard[i] || done[i]) continue
                val first = placed.outputStartUs * SOUND_RATE / 1_000_000
                val last = (placed.outputStartUs + placed.lengthUs) * SOUND_RATE / 1_000_000
                if (first >= end) continue
                if (last <= start) {
                    done[i] = true
                    closeSound(i)
                    continue
                }
                val from = max(start, first)
                val to = min(end, last)
                val frames = (to - from).toInt()
                val part = FloatArray(frames * channels)
                // The part's sound is read in order: whatever it skipped is read past.
                val skip = (from - first - read[i]).toInt()
                if (skip > 0) sound(i).read(FloatArray(skip * channels), 0, skip)
                sound(i).read(part, 0, frames)
                read[i] = to - first
                val fade = timeline.crossfadeUs * SOUND_RATE / 1_000_000
                for (f in 0 until frames) {
                    val frame = from + f
                    var gain = 1f
                    if (fade > 0 && i > 0) gain = min(gain, ((frame - first).toFloat() / fade).coerceIn(0f, 1f))
                    if (fade > 0 && i < timeline.parts.size - 1) gain = min(gain, ((last - frame).toFloat() / fade).coerceIn(0f, 1f))
                    val at = ((from - start).toInt() + f) * channels
                    for (c in 0 until channels) mix[at + c] += part[f * channels + c] * gain
                }
            }
            position = end
            for (i in mix.indices) mix[i] = mix[i].coerceIn(-1f, 1f)
            return SoundChunk(start * 1_000_000 / SOUND_RATE, end * 1_000_000 / SOUND_RATE, mix)
        }
    }

    /** A sound played from the start of the edited video, over and over to its end. */
    private class LoopSound(
        /** Its samples at 48 kHz, interleaved in [channels]. */
        private val samples: FloatArray,
        /** Its channels. */
        val channels: Int,
    ) {
        /** Adds it from [position] in the edited video into [mix], in [into] channels, at [volume]. */
        fun addTo(mix: FloatArray, position: Long, into: Int, volume: Float) {
            val frames = samples.size / channels
            if (frames == 0) return
            for (f in 0 until mix.size / into) {
                val at = ((position + f) % frames).toInt()
                for (c in 0 until into) mix[f * into + c] += samples[at * channels + min(c, channels - 1)] * volume
            }
        }

        companion object {
            /** The sound in the file at [path], decoded whole. */
            suspend fun of(path: String): LoopSound {
                val track = Mp4Samples.read(path)?.audio
                if (track != null && decodable(track.codec, track.description?.toBytesJs(), false, 0, 0, track.sampleRate, track.channels).await<JsBoolean>().toBoolean()) {
                    return LoopSound(decodeTrack(path, track), track.channels.coerceIn(1, 2))
                }
                // Anything else the browser plays, through its own audio decoder.
                val bytes = platformFileSystem.read(path.toPath()) { readByteArray() }
                val decoded = decodeWholeSound(bytes.toBytesJs(), SOUND_RATE, 2).await<BytesJs?>()
                    ?: throw MediaException(MediaFailure.NotImplemented)
                return LoopSound(floatsOf(decoded.toByteArray()), 2)
            }

            /** [track]'s sound from its start, at 48 kHz, in its own channels up to two. */
            private suspend fun decodeTrack(path: String, track: Mp4Samples.Track): FloatArray {
                val channels = track.channels.coerceIn(1, 2)
                val decoder = newDecoder(track.codec, track.description?.toBytesJs(), false, 0, 0, track.sampleRate, track.channels)
                val handle = platformFileSystem.openReadOnly(path.toPath())
                var out = FloatArray(0)
                var resampler: Resampler? = null
                var next = 0
                try {
                    while (true) {
                        val more = awaitDecoded(decoder) {
                            if (next >= track.samples.size) {
                                false
                            } else {
                                val sample = track.samples[next++]
                                decodeSample(decoder, Mp4Samples.bytesOf(handle, sample).toBytesJs(), sample.presentationUs.toDouble(), sample.durationUs.toDouble(), true)
                                true
                            }
                        }
                        if (!more) break
                        val rate = soundRate(decoder)
                        val timeUs = soundTimestamp(decoder)
                        var samples = floatsOf(takeSound(decoder, channels).toByteArray())
                        // The encoder's priming, which plays before the start, is left out, and so is
                        // the padding after the end, which would break the loop's step.
                        val frames = samples.size / channels
                        val skip = if (timeUs < 0) minOf(frames, ((-timeUs) * rate / 1_000_000).toInt()) else 0
                        val keep = ((track.endUs - timeUs) * rate / 1_000_000).toInt().coerceIn(skip, frames)
                        samples = samples.copyOfRange(skip * channels, keep * channels)
                        val resample = resampler ?: Resampler(rate, SOUND_RATE, channels).also { resampler = it }
                        out += resample.process(samples)
                    }
                } finally {
                    closeDecoder(decoder)
                    handle.close()
                }
                return out
            }
        }
    }

    private companion object {
        /** The edited video's sound rate. */
        const val SOUND_RATE = 48_000

        /** How many sound frames are mixed at a time. */
        const val CHUNK_FRAMES = 4096

        /** How many frames the encoder may hold before the next is drawn. */
        const val ENCODER_AHEAD = 4
    }
}
