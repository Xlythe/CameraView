package com.xlythe.camera.compose

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteOrder

/**
 * [VideoContract] on this device's media3 export, through camera-view's VideoEditor, checked by
 * the device's own decoders, as a player would decode it. Reads only the contract's own files.
 */
@RunWith(AndroidJUnit4::class)
class VideoContractDeviceTest : VideoContract() {
    override fun withVideos(test: suspend VideoScene.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "video-contract-${System.nanoTime()}").apply { mkdirs() }
        try {
            runBlocking { AndroidVideoScene(folder.path, this, AndroidVideos(context.applicationContext, MediaIo())).test() }
        } finally {
            folder.deleteRecursively()
        }
    }
}

/** Videos on Android: exported by [platform], decoded by MediaCodec. */
internal class AndroidVideoScene(
    override val folder: String,
    override val scope: CoroutineScope,
    platform: AndroidVideos,
) : VideoScene() {
    override val exporter = VideoExporter(platform)

    /** Whether the run asked, with `-e keep true`, for every decoded file and what its sound decoded to. */
    private val keep = InstrumentationRegistry.getArguments().getString("keep") == "true"

    override val platformName: String = "${Build.MANUFACTURER} ${Build.MODEL}, API ${Build.VERSION.SDK_INT}"

    override fun report(line: String) {
        println("VideoContract: $line")
        android.util.Log.i("VideoContract", line)
    }

    /**
     * Asks media3 for the encoder an export gets, as camera-view's editor does: media3 encodes
     * landscape and turns the result, and where its encoder can't write a size, writes the nearest
     * one it can.
     */
    @OptIn(UnstableApi::class)
    override fun writtenSize(width: Int, height: Int): Pair<Int, Int> {
        val portrait = width < height
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(if (portrait) height else width)
            .setHeight(if (portrait) width else height)
            .setFrameRate(30f)
            .setColorInfo(ColorInfo.SDR_BT709_LIMITED)
            .build()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val encoder = DefaultEncoderFactory.Builder(context).build().createForVideoEncoding(format, null)
        try {
            val configured = encoder.configurationFormat
            val size = if (portrait) configured.height to configured.width else configured.width to configured.height
            if (size != width to height) report("${encoder.name} writes ${width}x$height as ${size.first}x${size.second}")
            return size
        } finally {
            encoder.release()
        }
    }

    override suspend fun decode(
        path: String,
        onFrame: (timeUs: Long, width: Int, height: Int, argb: IntArray) -> Unit,
    ): VideoContract.DecodedSound? = withContext(Dispatchers.IO) {
        if (keep) {
            val kept = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "probe-out").apply { mkdirs() }
            File(path).copyTo(File(kept, File(path).name), overwrite = true)
        }
        val turn = Mp4Info.read(path)?.video?.rotationDegrees ?: 0
        decodeVideo(path) { timeUs, width, height, argb ->
            val (w, h, upright) = turned(argb, width, height, turn)
            onFrame(timeUs, w, h, upright)
        }
        decodeSound(path)
    }

    /** Decodes [path]'s video, handing each frame to [onFrame] as ARGB, in the order it's shown. */
    private fun decodeVideo(path: String, onFrame: (Long, Int, Int, IntArray) -> Unit) {
        val extractor = MediaExtractor()
        extractor.setDataSource(path)
        try {
            val track = (0 until extractor.trackCount).first { mimeOf(extractor, it).startsWith("video/") }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec = MediaCodec.createDecoderByType(mimeOf(extractor, track))
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                pump(extractor, codec) { index, info ->
                    val image = codec.getOutputImage(index)
                    if (image != null && info.size > 0) {
                        val crop = image.cropRect
                        val width = crop.width()
                        val height = crop.height()
                        val (yPlane, uPlane, vPlane) = image.planes
                        val argb = IntArray(width * height) { i ->
                            val x = crop.left + i % width
                            val y = crop.top + i / width
                            val luma = yPlane.buffer.get(y * yPlane.rowStride + x * yPlane.pixelStride).toInt() and 0xFF
                            val chromaAt = { plane: android.media.Image.Plane ->
                                plane.buffer.get((y / 2) * plane.rowStride + (x / 2) * plane.pixelStride).toInt() and 0xFF
                            }
                            argbOf(luma, chromaAt(uPlane), chromaAt(vPlane))
                        }
                        image.close()
                        onFrame(info.presentationTimeUs, width, height, argb)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    /**
     * Decodes [path]'s sound to mono, or null where it has none. The decoder itself drops the
     * encoder's priming and padding that the extractor reads from the edit list, so the first
     * sample it hands back plays that long after the first one it was given.
     */
    private fun decodeSound(path: String): VideoContract.DecodedSound? {
        val extractor = MediaExtractor()
        extractor.setDataSource(path)
        try {
            val track = (0 until extractor.trackCount).firstOrNull { mimeOf(extractor, it).startsWith("audio/") } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val delay = if (format.containsKey(MediaFormat.KEY_ENCODER_DELAY)) format.getInteger(MediaFormat.KEY_ENCODER_DELAY) else 0
            val firstUs = extractor.sampleTime
            val codec = MediaCodec.createDecoderByType(mimeOf(extractor, track))
            val mono = ArrayList<Short>()
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                pump(extractor, codec, onFormat = {
                    rate = it.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = it.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }) { index, info ->
                    val buffer = codec.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                    buffer.position(info.offset)
                    val shorts = buffer.asShortBuffer()
                    val frames = (info.size / 2) / channels
                    for (f in 0 until frames) {
                        var sum = 0
                        for (c in 0 until channels) sum += shorts.get(f * channels + c)
                        mono += (sum / channels).toShort()
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            } finally {
                codec.release()
            }
            val startUs = firstUs + delay * 1_000_000L / rate
            if (keep) report("sound of ${File(path).name}: $rate Hz x$channels, delay $delay, first sample at $firstUs us, plays from $startUs us, ${mono.size} frames")
            return VideoContract.DecodedSound(rate, startUs.coerceAtLeast(0), mono.toShortArray())
        } finally {
            extractor.release()
        }
    }

    /**
     * Feeds [extractor]'s selected track to [codec] and hands each output buffer to [onOutput],
     * which releases it, until the end; [onFormat] hears of a change of output format.
     */
    private fun pump(
        extractor: MediaExtractor,
        codec: MediaCodec,
        onFormat: (MediaFormat) -> Unit = {},
        onOutput: (Int, MediaCodec.BufferInfo) -> Unit,
    ) {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        while (true) {
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(TIMEOUT_US)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(codec.outputFormat)
                output >= 0 -> {
                    val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    onOutput(output, info)
                    if (end) return
                }
            }
        }
    }

    private fun mimeOf(extractor: MediaExtractor, track: Int): String =
        extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME).orEmpty()

    /** A BT.601 limited-range YUV sample as ARGB. */
    private fun argbOf(y: Int, u: Int, v: Int): Int {
        val luma = (y - 16) * 1.164
        val r = (luma + 1.596 * (v - 128)).toInt().coerceIn(0, 255)
        val g = (luma - 0.813 * (v - 128) - 0.391 * (u - 128)).toInt().coerceIn(0, 255)
        val b = (luma + 2.018 * (u - 128)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** [argb], [width] by [height], turned [degrees] clockwise to stand upright. */
    private fun turned(argb: IntArray, width: Int, height: Int, degrees: Int): Triple<Int, Int, IntArray> = when (degrees) {
        90 -> Triple(height, width, IntArray(argb.size) { i -> argb[(height - 1 - i % height) * width + i / height] })
        180 -> Triple(width, height, IntArray(argb.size) { i -> argb[argb.size - 1 - i] })
        270 -> Triple(height, width, IntArray(argb.size) { i -> argb[(i % height) * width + (width - 1 - i / height)] })
        else -> Triple(width, height, argb)
    }

    private companion object {
        /** How long each dequeue waits. */
        const val TIMEOUT_US = 10_000L
    }
}
