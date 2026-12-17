package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Test cameras whose frames the library makes, as camera-view streams only from a real camera:
 * pictures encoded by Android's bitmap encoders and recordings by its H.264 encoder and MP4
 * muxer, filed in the media store as the camera's are.
 */
@Composable
internal actual fun rememberTestCameraProvider(): CameraProvider {
    val context = LocalContext.current
    val provider = remember(context) {
        SyntheticCameraProvider(AndroidSyntheticMedia, MediaStoreLibrary(context))
    }
    DisposableEffect(provider) {
        onDispose { provider.close() }
    }
    return provider
}

/** The test cameras' encoders on Android. */
internal object AndroidSyntheticMedia : SyntheticMedia {
    override val pictureFormats: Set<PictureFormat> = setOf(PictureFormat.JPEG, PictureFormat.PNG)

    override val videoType: MimeType = MimeType.MP4

    override fun encodePicture(
        bgra: ByteArray,
        width: Int,
        height: Int,
        format: PictureFormat,
    ): ByteArray {
        val argb = IntArray(width * height) { i ->
            val at = i * 4
            (0xFF shl 24) or (bgra[at + 2].toInt() and 0xFF shl 16) or
                (bgra[at + 1].toInt() and 0xFF shl 8) or (bgra[at].toInt() and 0xFF)
        }
        val bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
        try {
            val out = ByteArrayOutputStream()
            val compressed = when (format) {
                PictureFormat.PNG -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                else -> bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            check(compressed) { "Android couldn't encode a $format" }
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    override fun startVideo(
        path: String,
        width: Int,
        height: Int,
        frameRate: Int,
        location: GeoLocation?,
    ): SyntheticVideo = AvcVideo(path, width, height, frameRate, location)

    /** The JPEG quality pictures are written at. */
    private const val JPEG_QUALITY = 95
}

/**
 * A silent MP4 of H.264 frames, each converted to YUV 4:2:0 and queued into the encoder's input
 * images, which describe whatever layout the device's encoder takes, and muxed as it outputs them.
 */
private class AvcVideo(
    /** The file. */
    path: String,
    /** The frames' width. */
    private val width: Int,
    /** The frames' height. */
    private val height: Int,
    /** Frames a second. */
    frameRate: Int,
    /** Where it was recorded, written as the file's location, or null. */
    location: GeoLocation?,
) : SyntheticVideo {
    /** The encoder. */
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)

    /** The file's muxer, which writes the location as ISO 6709 in the movie's user data. */
    private val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
        location?.let { setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
    }

    /** The muxer's track, once the encoder has said its format. */
    private var track = -1

    /** Frames the muxer has taken. */
    private var written = 0

    /** Each frame's luma, and its two chroma planes, reused. */
    private val luma = ByteArray(width * height)

    /** The blue difference, a quarter of the luma's samples. */
    private val u = ByteArray(width * height / 4)

    /** The red difference. */
    private val v = ByteArray(width * height / 4)

    /** Where the encoder says what it output. */
    private val info = MediaCodec.BufferInfo()

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            muxer.release()
            throw e
        }
    }

    override fun append(bgra: ByteArray, ptsNanos: Long) {
        FramePixels.toYuv(
            FrameFormat.BGRA_8888, listOf(PlaneBytes(bgra, 0, width * 4, 4)),
            width, height, width, height, luma, u, v)
        val index = codec.dequeueInputBuffer(TIMEOUT_US)
        if (index >= 0) {
            val image = checkNotNull(codec.getInputImage(index)) { "No input image" }
            val planes = image.planes
            copyPlane(luma, width, height, planes[0].buffer, planes[0].rowStride, planes[0].pixelStride)
            copyPlane(u, width / 2, height / 2, planes[1].buffer, planes[1].rowStride, planes[1].pixelStride)
            copyPlane(v, width / 2, height / 2, planes[2].buffer, planes[2].rowStride, planes[2].pixelStride)
            codec.queueInputBuffer(index, 0, width * height * 3 / 2, ptsNanos / 1_000, 0)
        }
        drain(endOfStream = false)
    }

    override suspend fun finish(): Boolean {
        return try {
            val index = codec.dequeueInputBuffer(TIMEOUT_US * 10)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drain(endOfStream = true)
            val complete = track >= 0 && written > 0
            codec.stop()
            if (track >= 0) muxer.stop()
            complete
        } catch (e: IllegalStateException) {
            false
        } finally {
            codec.release()
            muxer.release()
        }
    }

    override fun abandon() {
        runCatching { codec.stop() }
        codec.release()
        runCatching { if (track >= 0) muxer.stop() }
        muxer.release()
    }

    /**
     * Moves what the encoder has output into the muxer: what's ready now, or everything up to
     * the end of the stream where [endOfStream] says it has been queued.
     */
    private fun drain(endOfStream: Boolean) {
        var waits = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (endOfStream) TIMEOUT_US else 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                }
                index >= 0 -> {
                    val buffer = checkNotNull(codec.getOutputBuffer(index))
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0 && track >= 0) {
                        buffer.position(info.offset).limit(info.offset + info.size)
                        muxer.writeSampleData(track, buffer, info)
                        written++
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                !endOfStream -> return
                ++waits > MAX_EOS_WAITS -> return
            }
        }
    }

    private companion object {
        /** How long to wait for one of the encoder's buffers, in microseconds. */
        const val TIMEOUT_US = 10_000L

        /** How many empty waits finishing allows before giving up on the end of the stream. */
        const val MAX_EOS_WAITS = 100

        /**
         * Copies a [width] by [height] plane from [source], packed, into [target], whose rows are
         * [rowStride] bytes apart and samples [pixelStride] apart.
         */
        fun copyPlane(
            source: ByteArray,
            width: Int,
            height: Int,
            target: ByteBuffer,
            rowStride: Int,
            pixelStride: Int,
        ) {
            target.order(ByteOrder.nativeOrder())
            for (y in 0 until height) {
                val row = y * rowStride
                if (pixelStride == 1) {
                    target.position(row)
                    target.put(source, y * width, width)
                } else {
                    for (x in 0 until width) target.put(row + x * pixelStride, source[y * width + x])
                }
            }
        }
    }
}
