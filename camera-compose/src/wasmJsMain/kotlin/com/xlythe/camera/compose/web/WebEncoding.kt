package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.SyntheticVideo
import kotlinx.coroutines.await
import okio.IOException
import kotlin.js.Promise

/**
 * What a browser's WebCodecs encode for a camera's recordings: H.264, as [probe] found, and
 * sound in [audioCodec], recorded in [channels].
 */
internal class WebEncodingSupport(
    /** The sound codec: AAC's or Opus's codec string, or empty where the browser encodes neither. */
    val audioCodec: String,
    /** The channels sound is recorded in. */
    val channels: Int,
) {
    /** Whether the browser encodes sound too. */
    val audio: Boolean
        get() = audioCodec.isNotEmpty()

    companion object {
        /** The channels recordings' sound is in: one, as a phone's camera app's often is. */
        private const val CHANNELS = 1

        /** The rate it's recorded at. */
        private const val SOUND_RATE = 48_000

        /**
         * What the browser encodes for a camera of [width] x [height] at [rate] a second, or null
         * where it encodes no H.264.
         */
        suspend fun probe(width: Int, height: Int, rate: Double): WebEncodingSupport? {
            if (encodableVideo(width, height, rate, false).isEmpty()) return null
            return WebEncodingSupport(encodableAudio(SOUND_RATE, CHANNELS).await<JsString>().toString(), CHANNELS)
        }
    }
}

/** A browser's WebCodecs encoders, for a video track, a sound track, or both. */
internal external interface EncoderJs : JsAny

/** A camera's frames and a microphone's sound being fed to an [EncoderJs]. */
internal external interface PumpJs : JsAny

/** Each codec's trial encode at a size, as [encodableVideo] started it, by codec and size. */
private val trials = mutableMapOf<String, Promise<JsBoolean>>()

/**
 * The H.264 codec string, or HEVC's where [hevc], whose profile and level the browser encodes
 * [width] x [height] frames at [rate] a second in, or empty where it encodes none: WebCodecs is
 * in every current browser, and its H.264 encoder in each but a few builds without one.
 *
 * A browser may say it encodes a profile and then stall a few frames in, as Playwright's WebKit
 * does with H.264's High and Main, so each profile it names is tried on a run of frames, all at
 * once and once a page, and the best that hands every frame back is chosen.
 */
internal suspend fun encodableVideo(width: Int, height: Int, rate: Double, hevc: Boolean): String {
    val named = namedVideoCodecs(width, height, rate, hevc).await<JsArray<JsString>>()
    val candidates = List(named.length) { named[it].toString() }
    val tried = candidates.map { codec -> trials.getOrPut("$codec ${width}x$height") { trialEncode(codec, width, height, rate) } }
    return candidates.zip(tried).firstOrNull { (_, trial) -> trial.await<JsBoolean>().toBoolean() }?.first.orEmpty()
}

/**
 * The codec strings, best first, of the H.264 profiles, or HEVC's where [hevc], whose level
 * holds [width] x [height] frames at [rate] a second and which the browser says it encodes.
 */
private fun namedVideoCodecs(width: Int, height: Int, rate: Double, hevc: Boolean): Promise<JsArray<JsString>> = js("""
    (async function () {
        if (typeof VideoEncoder === 'undefined' || typeof VideoFrame === 'undefined') return [];
        var blocks = Math.ceil(width / 16) * Math.ceil(height / 16);
        var perSecond = blocks * (rate > 0 ? rate : 30);
        var candidates = [];
        if (hevc) {
            // HEVC's levels by luma samples a second; level times 30 names it.
            var samples = width * height * (rate > 0 ? rate : 30);
            var levels = [[552960, 60], [3686400, 63], [7372800, 90], [16588800, 93], [33177600, 120],
                [66846720, 123], [133693440, 150], [267386880, 153], [534773760, 156], [1069547520, 183]];
            for (var i = 0; i < levels.length; i++) {
                if (samples <= levels[i][0]) {
                    candidates.push('hvc1.1.6.L' + levels[i][1] + '.B0');
                    break;
                }
            }
        } else {
            // H.264's levels by macroblocks a second and a frame: the lowest that holds these.
            var table = [[40500, 1620, 0x1e], [108000, 3600, 0x1f], [216000, 5120, 0x20], [245760, 8192, 0x28],
                [522240, 8704, 0x2a], [589824, 22080, 0x32], [983040, 36864, 0x33], [2073600, 36864, 0x34],
                [4177920, 139264, 0x3c]];
            var level = 0x3c;
            for (var j = 0; j < table.length; j++) {
                if (perSecond <= table[j][0] && blocks <= table[j][1]) { level = table[j][2]; break; }
            }
            var hex = (level < 16 ? '0' : '') + level.toString(16);
            // High, Main, then Constrained Baseline, which every H.264 encoder has.
            candidates.push('avc1.6400' + hex, 'avc1.4d00' + hex, 'avc1.42e0' + hex);
        }
        var named = [];
        for (var k = 0; k < candidates.length; k++) {
            try {
                var answer = await VideoEncoder.isConfigSupported({
                    codec: candidates[k], width: width, height: height,
                    bitrate: 4000000, framerate: rate > 0 ? rate : 30 });
                if (answer.supported) named.push(candidates[k]);
            } catch (e) {}
        }
        return named;
    })()
""")

/**
 * Whether [codec]'s encoder hands back each of a run of [width] x [height] frames at [rate] a
 * second within a moment of being given them.
 */
private fun trialEncode(codec: String, width: Int, height: Int, rate: Double): Promise<JsBoolean> = js("""
    (async function () {
        var WAIT_MILLIS = 2500, FRAMES = 8;
        var outputs = 0, failed = false, encoder = null;
        try {
            encoder = new VideoEncoder({ output: function () { outputs++; }, error: function () { failed = true; } });
            var settings = { codec: codec, width: width, height: height, bitrate: 4000000, framerate: rate > 0 ? rate : 30 };
            if (codec.indexOf('avc1') === 0) settings.avc = { format: 'avc' };
            if (codec.indexOf('hvc1') === 0) settings.hevc = { format: 'hevc' };
            encoder.configure(settings);
            var canvas;
            if (typeof OffscreenCanvas !== 'undefined') {
                canvas = new OffscreenCanvas(width, height);
            } else {
                canvas = document.createElement('canvas');
                canvas.width = width;
                canvas.height = height;
            }
            canvas.getContext('2d').fillRect(0, 0, width, height);
            for (var i = 0; i < FRAMES; i++) {
                var frame = new VideoFrame(canvas, { timestamp: i * 1000000 / (rate > 0 ? rate : 30) });
                encoder.encode(frame, { keyFrame: i === 0 });
                frame.close();
            }
            var timer = 0;
            await Promise.race([encoder.flush(), new Promise(function (resolve) { timer = setTimeout(resolve, WAIT_MILLIS); })]);
            clearTimeout(timer);
        } catch (e) {
            failed = true;
        }
        if (encoder && encoder.state !== 'closed') { try { encoder.close(); } catch (e) {} }
        return outputs === FRAMES && !failed;
    })()
""")

/**
 * The sound codec the browser encodes at [sampleRate] in [channels]: AAC where it has an AAC
 * encoder, as every other platform records, Opus where it doesn't, or empty for neither.
 */
internal fun encodableAudio(sampleRate: Int, channels: Int): Promise<JsString> = js("""
    (async function () {
        if (typeof AudioEncoder === 'undefined' || typeof AudioData === 'undefined') return '';
        var codecs = ['mp4a.40.2', 'opus'];
        for (var i = 0; i < codecs.length; i++) {
            try {
                var answer = await AudioEncoder.isConfigSupported({
                    codec: codecs[i], sampleRate: sampleRate, numberOfChannels: channels, bitrate: 128000 });
                if (answer.supported) return codecs[i];
            } catch (e) {}
        }
        return '';
    })()
""")

/**
 * Makes encoders: [videoCodec]'s for [width] x [height] frames at [rate] a second and
 * [bitsPerSecond], and [audioCodec]'s for [sampleRate] in [channels], where each is named. Each
 * encoded sample goes to [sample] with its track, 0 for video and 1 for sound, its bytes, when it
 * shows and for how long in microseconds, and whether a decoder may start at it; each track's
 * decoder configuration goes to [config] before its first sample, with its size or rate and
 * channels; an encoder's error goes to [failed].
 */
internal fun newEncoder(
    videoCodec: String, width: Int, height: Int, rate: Double, bitsPerSecond: Int,
    audioCodec: String, sampleRate: Int, channels: Int,
    sample: (Int, BytesJs, Double, Double, Boolean) -> Unit,
    config: (Int, BytesJs?, Int, Int) -> Unit,
    failed: (String) -> Unit,
): EncoderJs = js("""
    (function () {
        function bytesOf(description) {
            if (!description) return null;
            var view = description instanceof ArrayBuffer ? new Uint8Array(description)
                : new Uint8Array(description.buffer, description.byteOffset, description.byteLength);
            return view.slice();
        }
        function fail(e) { failed((e && e.name) || String(e)); }
        var encoder = { video: null, audio: null, sentVideo: false, sentAudio: false, failed: false };
        if (videoCodec) {
            encoder.video = new VideoEncoder({
                output: function (chunk, meta) {
                    if (!encoder.sentVideo) {
                        encoder.sentVideo = true;
                        config(0, bytesOf(meta && meta.decoderConfig && meta.decoderConfig.description), width, height);
                    }
                    var bytes = new Uint8Array(chunk.byteLength);
                    chunk.copyTo(bytes);
                    sample(0, bytes, chunk.timestamp, chunk.duration || 0, chunk.type === 'key');
                },
                error: function (e) { encoder.failed = true; fail(e); }
            });
            var settings = { codec: videoCodec, width: width, height: height, bitrate: bitsPerSecond,
                framerate: rate > 0 ? rate : 30 };
            if (videoCodec.indexOf('avc1') === 0) settings.avc = { format: 'avc' };
            if (videoCodec.indexOf('hvc1') === 0) settings.hevc = { format: 'hevc' };
            encoder.video.configure(settings);
        }
        if (audioCodec) {
            encoder.audio = new AudioEncoder({
                output: function (chunk, meta) {
                    if (!encoder.sentAudio) {
                        encoder.sentAudio = true;
                        config(1, bytesOf(meta && meta.decoderConfig && meta.decoderConfig.description), sampleRate, channels);
                    }
                    var bytes = new Uint8Array(chunk.byteLength);
                    chunk.copyTo(bytes);
                    sample(1, bytes, chunk.timestamp, chunk.duration || 0, true);
                },
                error: function (e) { encoder.failed = true; fail(e); }
            });
            encoder.audio.configure({ codec: audioCodec, sampleRate: sampleRate, numberOfChannels: channels, bitrate: 128000 });
        }
        encoder.encodeImage = function (source, timestampUs, durationUs, key) {
            var video = encoder.video;
            if (!video || video.state !== 'configured') return false;
            if (!key && video.encodeQueueSize > 4) return false;
            var options = { timestamp: Math.round(timestampUs) };
            if (durationUs > 0) options.duration = Math.round(durationUs);
            var frame = new VideoFrame(source, options);
            video.encode(frame, { keyFrame: key });
            frame.close();
            return true;
        };
        encoder.encodeSound = function (floats, frames, channels, sampleRate, timestampUs) {
            var audio = encoder.audio;
            if (!audio || audio.state !== 'configured') return;
            var data = new AudioData({ format: 'f32-planar', sampleRate: sampleRate, numberOfFrames: frames,
                numberOfChannels: channels, timestamp: Math.round(timestampUs), data: floats });
            audio.encode(data);
            data.close();
        };
        return encoder;
    })()
""")

/**
 * Encodes [source], a canvas, video or VideoFrame, as a frame shown [timestampUs] after the start
 * for [durationUs], as a key frame where [key]; dropped where the encoder is too far behind, as
 * a camera drops frames, unless it's a key frame.
 */
internal fun encodeImage(encoder: EncoderJs, source: JsAny, timestampUs: Double, durationUs: Double, key: Boolean): Boolean =
    js("encoder.encodeImage(source, timestampUs, durationUs, key)")

/** Encodes [bgra], a [width] x [height] frame, as [encodeImage] does, waiting rather than dropping. */
internal fun encodeBgra(
    encoder: EncoderJs, bgra: BytesJs, width: Int, height: Int, timestampUs: Double, durationUs: Double, key: Boolean,
): Unit = js("""
    (function () {
        var video = encoder.video;
        if (!video || video.state !== 'configured') return;
        var options = { format: 'BGRA', codedWidth: width, codedHeight: height, timestamp: Math.round(timestampUs) };
        if (durationUs > 0) options.duration = Math.round(durationUs);
        var frame = new VideoFrame(bgra, options);
        video.encode(frame, { keyFrame: key });
        frame.close();
    })()
""")

/**
 * Encodes [frames] samples in each of [channels], [planar]'s little-endian floats one channel
 * after another, at [sampleRate], heard [timestampUs] after the start.
 */
internal fun encodeSound(
    encoder: EncoderJs, planar: BytesJs, frames: Int, channels: Int, sampleRate: Int, timestampUs: Double,
): Unit = js(
    "encoder.encodeSound(new Float32Array(planar.buffer, planar.byteOffset, frames * channels), frames, channels, sampleRate, timestampUs)"
)

/** How many frames wait for [encoder]'s video encoder. */
internal fun videoBacklog(encoder: EncoderJs): Int = js("encoder.video ? encoder.video.encodeQueueSize : 0")

/**
 * Hands over every sample the encoders still hold and closes them; true once they have, false
 * where one failed.
 */
internal fun finishEncoder(encoder: EncoderJs): Promise<JsBoolean> = js("""
    (function () {
        var parts = [encoder.video, encoder.audio].filter(function (e) { return e && e.state === 'configured'; });
        return Promise.all(parts.map(function (e) { return e.flush(); })).then(function () {
            parts.forEach(function (e) { try { e.close(); } catch (x) {} });
            return !encoder.failed;
        }, function () {
            parts.forEach(function (e) { try { e.close(); } catch (x) {} });
            return false;
        });
    })()
""")

/** Closes [encoder]'s encoders, dropping what they hold. */
internal fun abandonEncoder(encoder: EncoderJs): Unit = js("""
    (function () {
        [encoder.video, encoder.audio].forEach(function (e) {
            if (e && e.state !== 'closed') { try { e.close(); } catch (x) {} }
        });
    })()
""")

/**
 * Feeds [encoder] the camera's frames from [video], [sw] x [sh] of them from ([sx], [sy]) drawn at
 * [width] x [height], mirrored where [mirrored], each drawn through [draw] where it draws them with
 * the session's effects; and [audio]'s sound where it's given, at [sampleRate] in [channels].
 *
 * Each frame is stamped with when it came, from the start, less any pauses; at a [steadyRate],
 * on that rate's ticks, leaving out frames that come too soon; at a [slowRate], each frame a
 * thirtieth of a second after the last, read from the camera's track at its own rate where the
 * browser lets a page read one. A key frame comes at least every [keyEveryMillis].
 */
internal fun pumpInto(
    encoder: EncoderJs, video: VideoJs, sx: Int, sy: Int, sw: Int, sh: Int, width: Int, height: Int,
    mirrored: Boolean, steadyRate: Int, slowRate: Int, keyEveryMillis: Double,
    audio: MediaStreamJs?, sampleRate: Int, channels: Int,
    draw: (JsAny) -> JsAny?,
): PumpJs = js("""
    (function () {
        var MAX_REPEATS = 3;
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        if (mirrored) { context.translate(width, 0); context.scale(-1, 1); }
        var pump = { running: true, paused: false, pausedAt: 0, pausedFor: 0, start: performance.now(),
            last: -1, lastKey: -Infinity, slowIndex: 0, timer: 0, reader: null, track: null, audio: null,
            waitingForSound: !!audio, heard: null };
        // A recording with sound starts as its sound does, which a loaded machine's audio takes
        // a while to, so both tracks start together.
        pump.soundStarted = new Promise(function (resolve) { pump.heard = resolve; });
        if (!audio) pump.heard(true);
        function now() {
            var at = pump.paused ? pump.pausedAt : performance.now();
            return at - pump.start - pump.pausedFor;
        }
        pump.now = now;
        function encodeFrom(source, millis) {
            var drawn = draw(source) || source;
            context.drawImage(drawn, sx, sy, sw, sh, 0, 0, width, height);
            var key = millis - pump.lastKey >= keyEveryMillis;
            var period = steadyRate > 0 ? 1000 / steadyRate : 0;
            if (encoder.encodeImage(canvas, millis * 1000, period * 1000, key) && key) pump.lastKey = millis;
        }
        function onFrame(at) {
            pump.lastFrameAt = performance.now();
            if (!pump.running || pump.paused || pump.waitingForSound || video.readyState < 2) return;
            var millis = at - pump.start - pump.pausedFor;
            if (millis < 0) millis = 0;
            if (steadyRate > 0) {
                var tick = Math.round(millis * steadyRate / 1000);
                if (tick <= pump.last) return;
                // A tick or two the camera missed shows the frame before again, as a camera's
                // encoder repeats its last frame, so the rate stays steady.
                if (pump.last >= 0) {
                    for (var missed = pump.last + 1; missed < tick && missed <= pump.last + MAX_REPEATS; missed++) {
                        encoder.encodeImage(canvas, missed * 1000000 / steadyRate, 1000000 / steadyRate, false);
                    }
                }
                pump.last = tick;
                millis = tick * 1000 / steadyRate;
            } else {
                if (millis <= pump.last) return;
                pump.last = millis;
            }
            encodeFrom(video, millis);
        }
        var processing = slowRate > 0 && typeof MediaStreamTrackProcessor !== 'undefined' &&
            video.srcObject && video.srcObject.getVideoTracks().length > 0;
        if (processing) {
            // Every frame the camera sends, at its own rate, faster than a page paints.
            pump.track = video.srcObject.getVideoTracks()[0].clone();
            pump.reader = new MediaStreamTrackProcessor({ track: pump.track }).readable.getReader();
            (function read() {
                pump.reader.read().then(function (result) {
                    if (result.done) return;
                    var frame = result.value;
                    if (pump.running && !pump.paused) {
                        var millis = pump.slowIndex++ * 1000 / 30;
                        encodeFrom(frame, millis);
                    }
                    frame.close();
                    if (pump.running) read();
                }, function () {});
            })();
        } else {
            // Drawn with each camera frame where the browser says when one shows, and on a
            // timer too, which keeps the recording going where the video isn't on screen.
            var period = 1000 / (steadyRate > 0 ? steadyRate : 30);
            var onVideoFrame = function (when, metadata) {
                if (!pump.running) return;
                // When the camera captured it, where the browser says, on the page's clock.
                var captured = metadata && metadata.captureTime;
                var at = performance.now();
                onFrame(captured && Math.abs(captured - at) < 1000 ? captured : at);
                video.requestVideoFrameCallback(onVideoFrame);
            };
            if (video.requestVideoFrameCallback) video.requestVideoFrameCallback(onVideoFrame);
            pump.lastFrameAt = performance.now();
            pump.timer = setInterval(function () {
                if (performance.now() - pump.lastFrameAt > period * 1.5) onFrame(performance.now());
            }, period);
        }
        if (audio) {
            var Context = globalThis.AudioContext || globalThis.webkitAudioContext;
            var audioContext = new Context({ sampleRate: sampleRate });
            var source = audioContext.createMediaStreamSource(audio);
            var processor = audioContext.createScriptProcessor(4096, channels, channels);
            var silent = audioContext.createGain();
            silent.gain.value = 0;
            var origin = null;
            var heard = 0;
            var next = 0;
            processor.onaudioprocess = function (event) {
                if (!pump.running) return;
                var input = event.inputBuffer;
                var count = input.length;
                if (origin === null) origin = performance.now() - count / input.sampleRate * 1000;
                if (pump.waitingForSound) {
                    pump.waitingForSound = false;
                    pump.start = origin;
                    pump.heard(true);
                }
                var heardAt = origin + heard / input.sampleRate * 1000;
                heard += count;
                if (pump.paused) return;
                var millis = heardAt - pump.start - pump.pausedFor;
                if (millis + count / input.sampleRate * 1000 <= 0) return;
                // The sound runs on without gaps or overlaps, as an audio clock does.
                if (millis < next) millis = next;
                next = millis + count / input.sampleRate * 1000;
                var planar = new Float32Array(count * channels);
                for (var c = 0; c < channels; c++) planar.set(input.getChannelData(Math.min(c, input.numberOfChannels - 1)), c * count);
                encoder.encodeSound(planar, count, channels, input.sampleRate | 0, millis * 1000);
            };
            source.connect(processor);
            processor.connect(silent);
            silent.connect(audioContext.destination);
            if (audioContext.state === 'suspended') audioContext.resume();
            pump.audio = { context: audioContext, source: source, processor: processor };
        }
        return pump;
    })()
""")

/**
 * Whether [pump]'s sound starts within [timeoutMillis], once the recording's clock starts with
 * it; where it doesn't, the clock starts anyway and the sound joins when it comes. True at once
 * for a pump without sound.
 */
internal fun soundStarted(pump: PumpJs, timeoutMillis: Int): Promise<JsBoolean> = js("""
    (function () {
        var timer = 0;
        var late = new Promise(function (resolve) { timer = setTimeout(function () { resolve(false); }, timeoutMillis); });
        return Promise.race([pump.soundStarted, late]).then(function (heard) {
            clearTimeout(timer);
            if (pump.waitingForSound) {
                pump.waitingForSound = false;
                pump.start = performance.now();
            }
            return heard;
        });
    })()
""")

/** Pauses [pump], or resumes it where [paused] is false; nothing is fed meanwhile. */
internal fun pausePump(pump: PumpJs, paused: Boolean): Unit = js("""
    (function () {
        if (paused && !pump.paused) { pump.paused = true; pump.pausedAt = performance.now(); }
        if (!paused && pump.paused) { pump.paused = false; pump.pausedFor += performance.now() - pump.pausedAt; }
    })()
""")

/** How long [pump] has fed its encoder, less pauses, in milliseconds. */
internal fun pumpTime(pump: PumpJs): Double = js("pump.now()")

/** Stops feeding [pump]'s encoder, letting the microphone's graph go. */
internal fun stopPump(pump: PumpJs): Unit = js("""
    (function () {
        pump.running = false;
        if (pump.timer) clearInterval(pump.timer);
        if (pump.reader) { try { pump.reader.cancel(); } catch (e) {} }
        if (pump.track) pump.track.stop();
        if (pump.audio) {
            pump.audio.processor.onaudioprocess = null;
            try { pump.audio.source.disconnect(); pump.audio.processor.disconnect(); } catch (e) {}
            if (pump.audio.context.close) pump.audio.context.close();
        }
    })()
""")

/** Whether the browser reads a camera's track frame by frame, faster than the page paints. */
internal fun readsEveryFrame(): Boolean = js("typeof MediaStreamTrackProcessor !== 'undefined'")

/**
 * Writes an encoder's samples into [writer]: the video track as the first sample of
 * [videoCodec] comes, and the sound track as [audioCodec]'s does, telling [written] how many
 * bytes the samples take after each.
 */
internal class EncodedSink(
    /** The MP4 it writes. */
    private val writer: Mp4Writer,
    /** The codec the video is encoded in. */
    private val videoCodec: String,
    /** The codec the sound is encoded in, or empty for none. */
    private val audioCodec: String,
    /** Told where the file can't be written. */
    private val failed: () -> Unit,
    /** Told the bytes written so far, after each sample. */
    private val written: (Long) -> Unit,
) {
    /** The video track, once its configuration has come. */
    private var video: Mp4Writer.Track? = null

    /** The sound track, once its configuration has come. */
    private var audio: Mp4Writer.Track? = null

    /** Whether it has stopped writing, finished or not. */
    private var ended = false

    /** Takes track [track]'s decoder configuration: [description], with its size, or its rate and channels. */
    fun config(track: Int, description: BytesJs?, first: Int, second: Int) {
        if (ended) return
        val config = description?.toByteArray()
        if (track == 0) {
            if (config == null) return fail()
            video = writer.add(
                if (videoCodec.startsWith("hvc1")) {
                    Mp4Writer.SampleEntry.Video("hvc1", "hvcC", config, first, second)
                } else {
                    Mp4Writer.SampleEntry.Video("avc1", "avcC", config, first, second)
                },
            )
        } else {
            audio = writer.add(soundEntry(audioCodec, config, first, second))
        }
    }

    /** Writes a sample of [track], shown [timestampUs] after the start for [durationUs]. */
    fun sample(track: Int, bytes: BytesJs, timestampUs: Double, durationUs: Double, key: Boolean) {
        if (ended) return
        val to = (if (track == 0) video else audio) ?: return
        try {
            writer.write(to, bytes.toByteArray(), timestampUs.toLong(), durationUs.toLong(), key)
        } catch (e: IOException) {
            return fail()
        }
        written(writer.sampleBytes)
    }

    /** Writes the movie box, and says whether the file is whole. */
    fun finish(): Boolean {
        if (ended) return false
        ended = true
        return try {
            writer.finish()
            true
        } catch (e: IOException) {
            false
        }
    }

    /** Stops writing, leaving the file to be deleted. */
    fun abandon() {
        ended = true
        writer.abandon()
    }

    /** Stops writing, and says the file couldn't be written. */
    private fun fail() {
        abandon()
        failed()
    }
}

    /**
     * The sample description of sound in [codec] at [sampleRate] in [channels], with its
     * encoder's [config]: an AudioSpecificConfig for AAC, an OpusHead for Opus.
     */
    internal fun soundEntry(codec: String, config: ByteArray?, sampleRate: Int, channels: Int): Mp4Writer.SampleEntry =
        if (codec == "opus") {
            // An OpusHead holds the decoder's pre-skip; libopus's at 48 kHz otherwise.
            val head = config?.takeIf { it.size >= 19 && it.decodeToString(0, 8) == "OpusHead" }
            val preSkip = head?.let { (it[10].toInt() and 0xFF) or ((it[11].toInt() and 0xFF) shl 8) } ?: OPUS_PRE_SKIP
            Mp4Writer.SampleEntry.Opus(channels, preSkip, sampleRate)
        } else {
            // WebKit's encoder gives a whole ES_Descriptor, where the box wants what's inside it.
            val specific = config?.let { if (it.firstOrNull()?.toInt() == ES_DESCRIPTOR) audioSpecificConfigIn(it, 0) else it }
            Mp4Writer.SampleEntry.Aac(sampleRate, channels, specific ?: aacConfig(sampleRate, channels))
        }

    /** AAC-LC's AudioSpecificConfig for [sampleRate] in [channels]. */
    private fun aacConfig(sampleRate: Int, channels: Int): ByteArray {
        val index = AAC_RATES.indexOf(sampleRate).takeIf { it >= 0 } ?: 3
        val bits = (2 shl 11) or (index shl 7) or (channels shl 3)
        return byteArrayOf((bits shr 8).toByte(), bits.toByte())
    }

    /** The rates AAC's sampling frequency index names, in its order. */
    private val AAC_RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** The samples libopus's decoder drops at the start, at 48 kHz. */
    private const val OPUS_PRE_SKIP = 312

    /** MPEG-4 Systems' tag for an elementary stream descriptor. */
    private const val ES_DESCRIPTOR = 0x03

/**
 * The AudioSpecificConfig in [descriptors], MPEG-4 Systems' descriptors from [from] on, as an esds
 * box holds them after its version and flags; or null where there's none.
 */
internal fun audioSpecificConfigIn(descriptors: ByteArray, from: Int): ByteArray? {
    var p = from
    while (p < descriptors.size) {
        val tag = descriptors[p++].toInt() and 0xFF
        // The length: seven bits a byte, while the top bit says more follow.
        var length = 0
        var more = true
        var read = 0
        while (more && read < 4) {
            if (p >= descriptors.size) return null
            val b = descriptors[p++].toInt() and 0xFF
            length = (length shl 7) or (b and 0x7F)
            more = b and 0x80 != 0
            read++
        }
        when (tag) {
            // The elementary stream descriptor: an id and flags, then what's inside.
            0x03 -> {
                if (p + 2 >= descriptors.size) return null
                val flags = descriptors[p + 2].toInt() and 0xFF
                p += 3
                if (flags and 0x80 != 0) p += 2
                if (flags and 0x40 != 0) p += 1 + (descriptors.getOrNull(p)?.toInt()?.and(0xFF) ?: return null)
                if (flags and 0x20 != 0) p += 2
            }
            // The decoder configuration: its fixed fields, then the specific information.
            0x04 -> p += 13
            0x05 -> return if (p + length <= descriptors.size && length > 0) descriptors.copyOfRange(p, p + length) else null
            else -> p += length
        }
    }
    return null
}

/**
 * The H.264 codec string for [width] x [height] frames at [rate] a second: Constrained Baseline,
 * at the lowest level that holds them, which every browser with an H.264 encoder encodes and
 * hands back, where some builds name High and Main but never encode them.
 */
internal fun h264Codec(width: Int, height: Int, rate: Double): String {
    val blocks = ((width + 15) / 16) * ((height + 15) / 16)
    val perSecond = blocks * (if (rate > 0) rate else 30.0)
    val level = H264_LEVELS.firstOrNull { (most, frame, _) -> perSecond <= most && blocks <= frame }?.third ?: 0x3c
    return "avc1.42e0" + level.toString(16).padStart(2, '0')
}

/** H.264's levels: the most macroblocks a second and a frame each holds, and its number. */
private val H264_LEVELS = listOf(
    Triple(40_500, 1_620, 0x1e), Triple(108_000, 3_600, 0x1f), Triple(216_000, 5_120, 0x20),
    Triple(245_760, 8_192, 0x28), Triple(522_240, 8_704, 0x2a), Triple(589_824, 22_080, 0x32),
    Triple(983_040, 36_864, 0x33), Triple(2_073_600, 36_864, 0x34), Triple(4_177_920, 139_264, 0x3c),
)

/**
 * A test camera's silent video, made frame by frame through WebCodecs into an MP4 at [path]: a
 * browser's encoder takes frames as fast as they're made, where its recorders take only what
 * plays in real time.
 */
internal class WebSyntheticVideo(
    path: String,
    /** The frames' width. */
    private val width: Int,
    /** The frames' height. */
    private val height: Int,
    /** Frames a second. */
    private val frameRate: Int,
    location: GeoLocation?,
) : SyntheticVideo {
    /** The MP4 it's written into. */
    private val writer = Mp4Writer(path, location)

    /** Whether the encoder or the file failed. */
    private var failed = false

    /** What writes the encoded frames. */
    private val sink = EncodedSink(writer, h264Codec(width, height, frameRate.toDouble()), "", failed = { failed = true }) {}

    /** The encoder. */
    private val encoder = newEncoder(
        h264Codec(width, height, frameRate.toDouble()), width, height, frameRate.toDouble(),
        maxOf(1_000_000, width * height * 3), "", 0, 0,
        sample = sink::sample, config = sink::config, failed = { failed = true },
    )

    /** How many frames have been appended. */
    private var frames = 0

    override fun append(bgra: ByteArray, ptsNanos: Long) {
        if (failed) return
        // A key frame each second, as a camera's recordings have.
        encodeBgra(encoder, bgra.toBytesJs(), width, height, ptsNanos / 1000.0, 0.0, frames++ % frameRate == 0)
    }

    override suspend fun finish(): Boolean {
        val encoded = finishEncoder(encoder).await<JsBoolean>().toBoolean()
        return encoded && !failed && sink.finish()
    }

    override fun abandon() {
        abandonEncoder(encoder)
        sink.abandon()
    }
}

/**
 * How many samples [codec]'s encoder puts before the sound at [sampleRate] in [channels], as its
 * decoder plays them: a click is encoded a known way in, and found again once decoded. AAC's
 * encoders write some, as every platform's do, which an MP4's edit list skips; the browser
 * doesn't say how many.
 */
private fun measuredDelay(codec: String, sampleRate: Int, channels: Int): Promise<JsNumber> = js("""
    (async function () {
        var FRAMES = 1024 * 12, AT = 4096;
        try {
            var chunks = [], config = null;
            var encoder = new AudioEncoder({
                output: function (chunk, meta) {
                    if (meta && meta.decoderConfig) config = meta.decoderConfig;
                    var bytes = new Uint8Array(chunk.byteLength);
                    chunk.copyTo(bytes);
                    chunks.push({ data: bytes, timestamp: chunk.timestamp });
                },
                error: function () {}
            });
            encoder.configure({ codec: codec, sampleRate: sampleRate, numberOfChannels: channels, bitrate: 128000 });
            var samples = new Float32Array(FRAMES * channels);
            for (var c = 0; c < channels; c++) samples[c * FRAMES + AT] = 0.9;
            var data = new AudioData({ format: 'f32-planar', sampleRate: sampleRate, numberOfFrames: FRAMES,
                numberOfChannels: channels, timestamp: 0, data: samples });
            encoder.encode(data);
            data.close();
            await encoder.flush();
            encoder.close();
            if (!config) return 0;
            var heard = [];
            var decoder = new AudioDecoder({
                output: function (d) {
                    var plane = new Float32Array(d.numberOfFrames);
                    d.copyTo(plane, { planeIndex: 0, format: 'f32-planar' });
                    heard.push(plane);
                    d.close();
                },
                error: function () {}
            });
            // WebKit's encoder gives a whole ES_Descriptor, which its own decoder can't take: the
            // AudioSpecificConfig inside is what decoders want.
            var description = config.description && new Uint8Array(config.description instanceof ArrayBuffer
                ? config.description : config.description.buffer, config.description.byteOffset || 0, config.description.byteLength);
            if (description && description[0] === 3) {
                var p = 0, specific = null;
                while (p < description.length && !specific) {
                    var tag = description[p++], length = 0, b;
                    do { b = description[p++]; length = (length << 7) | (b & 127); } while ((b & 128) && p < description.length);
                    if (tag === 3) {
                        var flags = description[p + 2];
                        p += 3;
                        if (flags & 128) p += 2;
                        if (flags & 64) p += 1 + description[p];
                        if (flags & 32) p += 2;
                    } else if (tag === 4) {
                        p += 13;
                    } else if (tag === 5) {
                        specific = description.slice(p, p + length);
                    } else {
                        p += length;
                    }
                }
                config = { codec: config.codec, sampleRate: config.sampleRate, numberOfChannels: config.numberOfChannels,
                    description: specific || undefined };
            }
            decoder.configure(config);
            chunks.forEach(function (chunk) {
                decoder.decode(new EncodedAudioChunk({ type: 'key', timestamp: chunk.timestamp, data: chunk.data }));
            });
            await decoder.flush();
            decoder.close();
            var loudest = 0, at = AT, n = 0;
            heard.forEach(function (plane) {
                for (var i = 0; i < plane.length; i++) {
                    if (Math.abs(plane[i]) > loudest) { loudest = Math.abs(plane[i]); at = n + i; }
                }
                n += plane.length;
            });
            return Math.max(0, at - AT);
        } catch (e) {
            return 0;
        }
    })()
""")

/** What [soundPriming] has found, by codec, rate and channels. */
private val primings = mutableMapOf<String, Long>()

/**
 * The samples [codec]'s encoder writes before the sound at [sampleRate] in [channels], for an
 * MP4's edit list to skip: AAC's, measured once; none for Opus, whose header says its own.
 */
internal suspend fun soundPriming(codec: String, sampleRate: Int, channels: Int): Long {
    if (!codec.startsWith("mp4a")) return 0
    val key = "$codec/$sampleRate/$channels"
    primings[key]?.let { return it }
    return measuredDelay(codec, sampleRate, channels).await<JsNumber>().toDouble().toLong().also { primings[key] = it }
}
