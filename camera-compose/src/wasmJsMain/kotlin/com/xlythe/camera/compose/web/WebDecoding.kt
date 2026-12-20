package com.xlythe.camera.compose.web

import kotlinx.coroutines.await
import kotlin.js.Promise

/**
 * A browser's WebCodecs decoder, for a video or a sound track, with what it has decoded and not
 * yet been taken: VideoFrames, or sound as planar floats.
 */
internal external interface DecoderJs : JsAny

/** A decoded frame, a VideoFrame. */
internal external interface FrameJs : JsAny

/**
 * Whether the browser decodes [codec] with [description], video of [width] x [height] where
 * [video], else sound at [sampleRate] in [channels].
 */
internal fun decodable(
    codec: String, description: BytesJs?, video: Boolean, width: Int, height: Int, sampleRate: Int, channels: Int,
): Promise<JsBoolean> = js("""
    (async function () {
        try {
            if (video) {
                if (typeof VideoDecoder === 'undefined') return false;
                var v = { codec: codec, codedWidth: width, codedHeight: height };
                if (description) v.description = description;
                return (await VideoDecoder.isConfigSupported(v)).supported === true;
            }
            if (typeof AudioDecoder === 'undefined') return false;
            var a = { codec: codec, sampleRate: sampleRate, numberOfChannels: channels };
            if (description) a.description = description;
            return (await AudioDecoder.isConfigSupported(a)).supported === true;
        } catch (e) {
            return false;
        }
    })()
""")

/**
 * Makes a decoder: [codec]'s, with [description], for video where [video], else for sound at
 * [sampleRate] in [channels]. Its output waits in its queue until taken.
 */
internal fun newDecoder(
    codec: String, description: BytesJs?, video: Boolean, width: Int, height: Int, sampleRate: Int, channels: Int,
): DecoderJs = js("""
    (function () {
        var decoder = { queue: [], failed: false, waiters: [], codec: null };
        function wake() {
            var waiting = decoder.waiters;
            decoder.waiters = [];
            waiting.forEach(function (w) { w(); });
        }
        decoder.wake = wake;
        function failed() { decoder.failed = true; wake(); }
        if (video) {
            decoder.codec = new VideoDecoder({
                output: function (frame) { decoder.queue.push(frame); wake(); },
                error: failed
            });
            var v = { codec: codec, codedWidth: width, codedHeight: height };
            if (description) v.description = description;
            decoder.codec.configure(v);
        } else {
            decoder.codec = new AudioDecoder({
                output: function (data) {
                    // Copied out at once as planar floats, so the browser's buffer goes back.
                    var planes = [];
                    for (var c = 0; c < data.numberOfChannels; c++) {
                        var plane = new Float32Array(data.numberOfFrames);
                        data.copyTo(plane, { planeIndex: c, format: 'f32-planar' });
                        planes.push(plane);
                    }
                    decoder.queue.push({ timestamp: data.timestamp, rate: data.sampleRate, frames: data.numberOfFrames, planes: planes });
                    data.close();
                    wake();
                },
                error: failed
            });
            var a = { codec: codec, sampleRate: sampleRate, numberOfChannels: channels };
            if (description) a.description = description;
            decoder.codec.configure(a);
        }
        if (decoder.codec.addEventListener) decoder.codec.addEventListener('dequeue', wake);
        return decoder;
    })()
""")

/** Decodes [bytes], a sample shown [timestampUs] after the start for [durationUs], a key frame where [key]. */
internal fun decodeSample(decoder: DecoderJs, bytes: BytesJs, timestampUs: Double, durationUs: Double, key: Boolean): Unit = js("""
    (function () {
        if (decoder.failed || decoder.codec.state !== 'configured') return;
        var init = { type: key ? 'key' : 'delta', timestamp: Math.round(timestampUs), data: bytes };
        if (durationUs > 0) init.duration = Math.round(durationUs);
        try {
            if (typeof EncodedVideoChunk !== 'undefined' && decoder.codec instanceof VideoDecoder) {
                decoder.codec.decode(new EncodedVideoChunk(init));
            } else {
                decoder.codec.decode(new EncodedAudioChunk(init));
            }
        } catch (e) {
            decoder.failed = true;
        }
    })()
""")

/** How many samples wait for [decoder]. */
internal fun decoderBacklog(decoder: DecoderJs): Int = js("decoder.codec.state === 'configured' ? decoder.codec.decodeQueueSize : 0")

/** How many decoded frames or runs of sound wait to be taken. */
internal fun decodedCount(decoder: DecoderJs): Int = js("decoder.queue.length")

/** Whether [decoder] has failed. */
internal fun decoderFailed(decoder: DecoderJs): Boolean = js("decoder.failed")

/** Resolves when [decoder] next outputs, takes a sample in, or fails; or after a moment anyway. */
internal fun decoderChanged(decoder: DecoderJs): Promise<JsAny?> = js("""
    new Promise(function (resolve) {
        decoder.waiters.push(resolve);
        setTimeout(resolve, 20);
    })
""")

/** Decodes everything [decoder] holds; true once it has, false where it failed. */
internal fun flushDecoder(decoder: DecoderJs): Promise<JsBoolean> = js("""
    (decoder.failed || decoder.codec.state !== 'configured') ? Promise.resolve(false) :
        decoder.codec.flush().then(function () { return !decoder.failed; }, function () { return false; })
""")

/** Takes the next decoded frame. */
internal fun takeFrame(decoder: DecoderJs): FrameJs = js("decoder.queue.shift()")

/** When [frame] shows, in microseconds. */
internal fun frameTimestamp(frame: FrameJs): Double = js("frame.timestamp")

/** Lets [frame] go. */
internal fun closeFrame(frame: FrameJs): Unit = js("frame.close()")

/** When the next run of decoded sound starts, in microseconds. */
internal fun soundTimestamp(decoder: DecoderJs): Double = js("decoder.queue[0].timestamp")

/** The next run of decoded sound's samples a second. */
internal fun soundRate(decoder: DecoderJs): Int = js("decoder.queue[0].rate")

/**
 * Takes the next run of decoded sound, mixed to [channels], interleaved, as little-endian
 * floats: a mono run is copied to each, and more than [channels] are averaged down.
 */
internal fun takeSound(decoder: DecoderJs, channels: Int): BytesJs = js("""
    (function () {
        var run = decoder.queue.shift();
        var count = run.frames;
        var out = new Float32Array(count * channels);
        var planes = run.planes;
        if (planes.length === channels) {
            for (var c = 0; c < channels; c++) {
                var p = planes[c];
                for (var i = 0; i < count; i++) out[i * channels + c] = p[i];
            }
        } else if (planes.length < channels) {
            for (var c2 = 0; c2 < channels; c2++) {
                var q = planes[Math.min(c2, planes.length - 1)];
                for (var j = 0; j < count; j++) out[j * channels + c2] = q[j];
            }
        } else {
            for (var k = 0; k < count; k++) {
                var sum = 0;
                for (var c3 = 0; c3 < planes.length; c3++) sum += planes[c3][k];
                for (var c4 = 0; c4 < channels; c4++) out[k * channels + c4] = sum / planes.length;
            }
        }
        return new Uint8Array(out.buffer);
    })()
""")

/** Closes [decoder], letting go of everything it holds. */
internal fun closeDecoder(decoder: DecoderJs): Unit = js("""
    (function () {
        decoder.queue.forEach(function (item) { if (item && item.close) item.close(); });
        decoder.queue = [];
        if (decoder.codec && decoder.codec.state !== 'closed') { try { decoder.codec.close(); } catch (e) {} }
        decoder.wake();
    })()
""")

/**
 * Decodes the whole file in [bytes] at [sampleRate] in [channels] with the browser's own audio
 * decoder, which reads every format the browser plays; resolves to its samples, interleaved, as
 * little-endian floats, or null where it can't.
 */
internal fun decodeWholeSound(bytes: BytesJs, sampleRate: Int, channels: Int): Promise<BytesJs?> = js("""
    (async function () {
        try {
            var Context = globalThis.OfflineAudioContext || globalThis.webkitOfflineAudioContext;
            var context = new Context(channels, 1, sampleRate);
            var copy = bytes.slice().buffer;
            var buffer = await context.decodeAudioData(copy);
            var count = buffer.length;
            var out = new Float32Array(count * channels);
            for (var c = 0; c < channels; c++) {
                var p = buffer.getChannelData(Math.min(c, buffer.numberOfChannels - 1));
                for (var i = 0; i < count; i++) out[i * channels + c] = p[i];
            }
            return new Uint8Array(out.buffer);
        } catch (e) {
            return null;
        }
    })()
""")

/** [bytes], little-endian floats, as floats. */
internal fun floatsOf(bytes: ByteArray): FloatArray = FloatArray(bytes.size / 4) { i ->
    val at = i * 4
    Float.fromBits(
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24),
    )
}

/** Waits until [decoder] has output to take, decoding what [feed] gives it; false at the end. */
internal suspend fun awaitDecoded(decoder: DecoderJs, feed: () -> Boolean): Boolean {
    var flushed = false
    while (decodedCount(decoder) == 0) {
        if (decoderFailed(decoder)) return false
        if (!flushed) {
            // Keeps a few samples waiting, so a decoder that holds frames back still outputs.
            if (decoderBacklog(decoder) < DECODE_AHEAD && feed()) continue
            if (decoderBacklog(decoder) == 0 && !feed()) {
                flushed = true
                if (!flushDecoder(decoder).await<JsBoolean>().toBoolean()) return decodedCount(decoder) > 0
                continue
            }
        } else {
            return false
        }
        decoderChanged(decoder).await<JsAny?>()
    }
    return true
}

/** How many samples a decoder is given ahead of what it has output. */
private const val DECODE_AHEAD = 4

/**
 * [decoder]'s frames in the order they show, fed by [feed]: a decoder hands them over in that
 * order, but not every browser's does, so a few are held and the earliest given first.
 */
internal class OrderedFrames(
    /** The decoder. */
    private val decoder: DecoderJs,
    /** Gives the decoder its next sample; false where there's none. */
    private val feed: () -> Boolean,
) {
    /** Frames taken from the decoder and not yet given, earliest first. */
    private val held = mutableListOf<Pair<Long, FrameJs>>()

    /** Whether the decoder has no more. */
    private var ended = false

    /** The next frame and when it shows, in microseconds; or null after the last. */
    suspend fun next(): Pair<Long, FrameJs>? {
        while (!ended && held.size < REORDER) {
            if (!awaitDecoded(decoder, feed)) {
                ended = true
                break
            }
            val frame = takeFrame(decoder)
            val time = frameTimestamp(frame).toLong()
            val at = held.indexOfFirst { it.first > time }.let { if (it < 0) held.size else it }
            held.add(at, time to frame)
        }
        return if (held.isEmpty()) null else held.removeAt(0)
    }

    /** Lets every held frame go. */
    fun close() {
        held.forEach { closeFrame(it.second) }
        held.clear()
    }

    private companion object {
        /** How many frames are held to put them in order. */
        const val REORDER = 4
    }
}
