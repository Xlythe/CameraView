package com.xlythe.camera.compose.media

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntSize
import com.sun.jna.Pointer
import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaPlatform
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.VideoEvent
import com.xlythe.camera.compose.VideoPlayer
import com.xlythe.camera.compose.desktop.CapsParser
import com.xlythe.camera.compose.desktop.CapsValue
import com.xlythe.camera.compose.desktop.PreviewFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.time.Duration

/**
 * The desktop's media, through GStreamer: pictures and frames decoded by its decoders, and video
 * played by playbin, with its frames drawn by Skia.
 */
internal class DesktopMedia(
    /** Reads media as a file. */
    override val io: MediaIo = MediaIo(),
    /** The runtime, loaded on first use; a machine without one fails each call. */
    private val runtime: () -> MediaRuntime = MediaRuntime::get,
    /**
     * Where a video's sound goes, in launch syntax: the system's output, or nowhere in tests,
     * which run on machines with no sound card.
     */
    private val audioSink: String = "autoaudiosink",
) : MediaPlatform {
    override suspend fun picture(path: String, mimeType: MimeType, size: IntSize): ImageBitmap =
        withContext(Dispatchers.IO) {
            val gst = loaded()
            // The decoder's pixels as stored: nothing here turns them as their metadata says.
            val image = try {
                decodeOne(gst, path, "$CONVERTER ! $FRAMES", seekNanos = null)
            } catch (e: MediaException) {
                // GStreamer's usual plugins decode neither HEIF nor DNG.
                if (e.failure == MediaFailure.IoError && mimeType in UNDECODED) {
                    throw MediaException(MediaFailure.NotImplemented, e)
                }
                throw e
            }
            image.scaledToCover(size).toComposeImageBitmap()
        }

    override suspend fun videoFrame(path: String, position: Duration, size: IntSize): ImageBitmap =
        withContext(Dispatchers.IO) {
            val gst = loaded()
            // Turned as the file's orientation tag says, as playbin's frames are.
            val description = "videoflip video-direction=auto ! $CONVERTER ! $FRAMES"
            decodeOne(gst, path, description, seekNanos = position.inWholeNanoseconds.coerceAtLeast(0))
                .scaledToCover(size).toComposeImageBitmap()
        }

    override fun openVideo(path: String, events: (VideoEvent) -> Unit): VideoPlayer =
        DesktopVideoPlayer(path, audioSink, runtime, events)

    /** The runtime, or a [MediaException] where the machine has none. */
    private fun loaded(): MediaRuntime = try {
        runtime()
    } catch (e: MediaRuntimeException) {
        throw MediaException(MediaFailure.NotImplemented, e)
    }

    /**
     * Decodes the file at [path] into [downstream], in launch syntax, prerolled on its first frame,
     * or on the frame at [seekNanos], clamped to the media's length, and copies that frame out.
     *
     * Software decoders go first: one frame isn't worth a hardware decoder's setup and teardown,
     * which for some take a third of a second. A file only hardware decodes is decoded by it.
     */
    private fun decodeOne(gst: MediaRuntime, path: String, downstream: String, seekNanos: Long?): Image {
        if (!File(path).isFile) throw MediaException(MediaFailure.NotFound)
        return try {
            decodePipeline(gst, path, "filesrc name=src ! decodebin force-sw-decoders=true ! $downstream", seekNanos)
        } catch (software: MediaException) {
            if (software.failure != MediaFailure.IoError) throw software
            try {
                decodePipeline(gst, path, "filesrc name=src ! decodebin ! $downstream", seekNanos)
            } catch (hardware: MediaException) {
                throw hardware.apply { addSuppressed(software) }
            }
        }
    }

    /** [decodeOne] through the whole pipeline [description]. */
    private fun decodePipeline(gst: MediaRuntime, path: String, description: String, seekNanos: Long?): Image {
        gst.pipeline(description).use { pipeline ->
            pipeline.set("src", "location", path)
            if (!gst.preroll(pipeline, DECODE_TIMEOUT_NANOS)) throw failure(pipeline)
            if (seekNanos != null && seekNanos > 0) {
                val duration = gst.durationNanos(pipeline)
                // The last frame starts before the end: a time past it shows no frame.
                val target = duration?.let { minOf(seekNanos, maxOf(0, it - LAST_FRAME_MARGIN_NANOS)) }
                    ?: seekNanos
                if (!gst.seek(pipeline, target) || !gst.awaitState(pipeline, DECODE_TIMEOUT_NANOS)) {
                    throw failure(pipeline)
                }
            }
            val sample = gst.prerollSample(pipeline, FRAMES_NAME, DECODE_TIMEOUT_NANOS)
                ?: throw failure(pipeline)
            return sample.use { it.toImage().image }
        }
    }

    /** The failure [pipeline]'s bus reports, as a [MediaException]. */
    private fun failure(pipeline: MediaPipeline): MediaException =
        when (val end = pipeline.awaitEnd(0)) {
            is PipelineEnd.Failed -> MediaException(failureOf(end), IllegalStateException(end.message))
            else -> MediaException(MediaFailure.IoError, IllegalStateException("Nothing decoded"))
        }

    companion object {
        /** The appsink frames come out of. */
        const val FRAMES_NAME = "frames"

        /** The appsink, in launch syntax: it holds the prerolled frame and keeps no other. */
        private const val FRAMES =
            "appsink name=$FRAMES_NAME sync=false max-buffers=1 enable-last-sample=false"

        /** A frame's conversion to BGRA, on the CPU: one frame isn't worth a GPU's upload. */
        private const val CONVERTER = "videoconvert ! video/x-raw,format=BGRA"

        /** Pictures a machine may have no decoder for, which fail as not implemented. */
        private val UNDECODED = setOf(MimeType.HEIC, MimeType.DNG)

        /** How long a decode may take. */
        private const val DECODE_TIMEOUT_NANOS = 10_000_000_000L

        /** How far before the end a time past it is moved, to land on the last frame. */
        private const val LAST_FRAME_MARGIN_NANOS = 1_000_000L
    }
}

/** What a failed pipeline's [end] means for the app: a missing file, or anything else. */
internal fun failureOf(end: PipelineEnd.Failed): MediaFailure {
    val text = "${end.message} ${end.details.orEmpty()}".lowercase()
    return when {
        "not found" in text || "no such file" in text || "could not open" in text ->
            MediaFailure.NotFound
        "permission denied" in text || "access is denied" in text -> MediaFailure.AccessDenied
        else -> MediaFailure.IoError
    }
}

/**
 * This BGRA sample's frame, copied out of GStreamer, or an [IllegalStateException] for a sample
 * of another kind.
 */
internal fun MediaSample.toImage(): PreviewFrame {
    val (width, height) = bgraSize(caps) ?: throw IllegalStateException("Not a BGRA frame: $caps")
    return read { data, length ->
        val stride = (length / height).toInt()
        check(stride >= width * PreviewFrame.BYTES_PER_PIXEL) { "A ${width}x$height frame of $length bytes" }
        PreviewFrame.copyOf(Pointer.nativeValue(data), stride, width, height)
    }
}

/** The size a BGRA frame's [caps] give, or null for caps of another kind. */
internal fun bgraSize(caps: String): Pair<Int, Int>? {
    val structure = CapsParser.parse(caps).firstOrNull() ?: return null
    val width = (structure.fields["width"] as? CapsValue.Scalar)?.text?.toIntOrNull()
    val height = (structure.fields["height"] as? CapsValue.Scalar)?.text?.toIntOrNull()
    val format = (structure.fields["format"] as? CapsValue.Scalar)?.text
    if (width == null || height == null || format != "BGRA") return null
    return width to height
}

/** This image scaled down, where it's larger, to no less than covers [size]. */
internal fun Image.scaledToCover(size: IntSize): Image {
    val scale = max(size.width / width.toFloat(), size.height / height.toFloat())
    if (scale >= 1f || size.width <= 0 || size.height <= 0) return this
    val scaledWidth = max(1, ceil(width * scale).toInt())
    val scaledHeight = max(1, ceil(height * scale).toInt())
    Surface.makeRasterN32Premul(scaledWidth, scaledHeight).use { surface ->
        surface.canvas.drawImageRect(
            this,
            Rect.makeWH(width.toFloat(), height.toFloat()),
            Rect.makeWH(scaledWidth.toFloat(), scaledHeight.toFloat()),
            FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
            null,
            true,
        )
        val scaled = surface.makeImageSnapshot()
        close()
        return scaled
    }
}
