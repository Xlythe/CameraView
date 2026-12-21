package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.BytesJs
import com.xlythe.camera.compose.web.FrameJs
import com.xlythe.camera.compose.web.Mp4Samples
import com.xlythe.camera.compose.web.OrderedFrames
import com.xlythe.camera.compose.web.awaitDecoded
import com.xlythe.camera.compose.web.closeDecoder
import com.xlythe.camera.compose.web.closeFrame
import com.xlythe.camera.compose.web.decodeSample
import com.xlythe.camera.compose.web.floatsOf
import com.xlythe.camera.compose.web.newDecoder
import com.xlythe.camera.compose.web.soundRate
import com.xlythe.camera.compose.web.soundTimestamp
import com.xlythe.camera.compose.web.takeSound
import com.xlythe.camera.compose.web.toByteArray
import com.xlythe.camera.compose.web.toBytesJs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import okio.use
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

/**
 * The video edit contract in a browser: exports written through WebCodecs, checked by decoding
 * them with the browser's WebCodecs decoders, frame by frame, turned upright as the file says.
 */
class WebVideoContractTest : VideoContract() {
    override fun withVideos(test: suspend VideoScene.() -> Unit): TestResult = runTest(timeout = 300.seconds) {
        withContext(Dispatchers.Default) {
            val folder = "/video-contract-${++runs}"
            platformFileSystem.createDirectories(folder.toPath())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                WebVideoScene(folder, scope).test()
            } finally {
                scope.cancel()
                platformFileSystem.deleteRecursively(folder.toPath())
            }
        }
    }

    private companion object {
        /** How many tests have run, so each has a folder of its own. */
        var runs = 0
    }
}

/** Videos in the browser: exported by [WebVideos], decoded by the browser's WebCodecs. */
internal class WebVideoScene(
    override val folder: String,
    override val scope: CoroutineScope,
) : VideoScene() {
    override val exporter = VideoExporter(WebVideos(MediaIo()))

    override val platformName: String = userAgent()

    override fun report(line: String) = println("VideoContract: $line")

    override suspend fun decode(
        path: String,
        onFrame: (timeUs: Long, width: Int, height: Int, argb: IntArray) -> Unit,
    ): VideoContract.DecodedSound? {
        val file = checkNotNull(Mp4Samples.read(path)) { "Can't read $path" }
        val turn = Mp4Info.read(path)?.video?.rotationDegrees ?: 0
        val video = checkNotNull(file.video) { "No video in $path" }
        platformFileSystem.openReadOnly(path.toPath()).use { handle ->
            val decoder = newDecoder(video.codec, video.description?.toBytesJs(), true, video.width, video.height, 0, 0)
            var next = 0
            val ordered = OrderedFrames(decoder) {
                if (next >= video.samples.size) {
                    false
                } else {
                    val s = video.samples[next++]
                    decodeSample(decoder, Mp4Samples.bytesOf(handle, s).toBytesJs(), s.presentationUs.toDouble(), s.durationUs.toDouble(), s.key)
                    true
                }
            }
            try {
                while (true) {
                    val (timeUs, frame) = ordered.next() ?: break
                    val pixels = uprightPixels(frame, turn)
                    closeFrame(frame)
                    if (timeUs < 0) continue
                    val width = pixelsWidth(pixels)
                    val height = pixelsHeight(pixels)
                    val rgba = pixelsData(pixels).toByteArray()
                    onFrame(timeUs, width, height, IntArray(width * height) {
                        val at = it * 4
                        (0xFF shl 24) or ((rgba[at].toInt() and 0xFF) shl 16) or
                            ((rgba[at + 1].toInt() and 0xFF) shl 8) or (rgba[at + 2].toInt() and 0xFF)
                    })
                }
            } finally {
                ordered.close()
                closeDecoder(decoder)
            }
            val audio = file.audio ?: return null
            val sound = newDecoder(audio.codec, audio.description?.toBytesJs(), false, 0, 0, audio.sampleRate, audio.channels)
            next = 0
            val samples = mutableListOf<Short>()
            var rate = audio.sampleRate
            var startUs = -1L
            try {
                while (awaitDecoded(sound) {
                        if (next >= audio.samples.size) {
                            false
                        } else {
                            val s = audio.samples[next++]
                            decodeSample(sound, Mp4Samples.bytesOf(handle, s).toBytesJs(), s.presentationUs.toDouble(), s.durationUs.toDouble(), true)
                            true
                        }
                    }) {
                    rate = soundRate(sound)
                    val timeUs = soundTimestamp(sound).toLong()
                    var floats = floatsOf(takeSound(sound, 1).toByteArray())
                    var at = timeUs
                    // What the edit list says plays before the start is left out, as a player does.
                    if (at < 0) {
                        val skip = minOf(floats.size, ((-at) * rate / 1_000_000).toInt())
                        floats = floats.copyOfRange(skip, floats.size)
                        at = 0
                    }
                    if (startUs < 0 && floats.isNotEmpty()) startUs = at
                    floats.forEach { samples += (it.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort() }
                }
            } finally {
                closeDecoder(sound)
            }
            return VideoContract.DecodedSound(rate, maxOf(0L, startUs), samples.toShortArray())
        }
    }
}

/** A decoded frame's pixels, upright. */
private external interface PixelsJs : JsAny

/** [frame], turned [turn] degrees clockwise, as RGBA pixels. */
private fun uprightPixels(frame: FrameJs, turn: Int): PixelsJs = js("""
    (function () {
        var w = frame.displayWidth, h = frame.displayHeight;
        var W = turn % 180 === 0 ? w : h, H = turn % 180 === 0 ? h : w;
        var canvas = new OffscreenCanvas(W, H);
        var c = canvas.getContext('2d', { willReadFrequently: true });
        c.translate(W / 2, H / 2);
        c.rotate(turn * Math.PI / 180);
        c.drawImage(frame, -w / 2, -h / 2, w, h);
        var data = c.getImageData(0, 0, W, H).data;
        return { width: W, height: H, data: new Uint8Array(data.buffer, data.byteOffset, data.byteLength) };
    })()
""")

private fun pixelsWidth(pixels: PixelsJs): Int = js("pixels.width")

private fun pixelsHeight(pixels: PixelsJs): Int = js("pixels.height")

private fun pixelsData(pixels: PixelsJs): BytesJs = js("pixels.data")

/** The browser's name and version, for timings. */
private fun userAgent(): String = js("navigator.userAgent")
