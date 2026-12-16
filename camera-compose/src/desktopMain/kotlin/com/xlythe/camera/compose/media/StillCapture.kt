package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.GeoLocation
import com.xlythe.camera.compose.Media
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MediaProgress
import com.xlythe.camera.compose.MimeType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** How a picture's pixels are stored relative to how the preview shows them. */
internal enum class StillOrientation {
    /**
     * Turned and mirrored as the preview shows them, with an EXIF orientation of normal, so a
     * viewer that ignores EXIF shows what the preview did. The desktop's default, where a mirrored
     * orientation is the common case (a laptop's camera faces its user) and viewers that honour
     * EXIF's mirrored orientations are not.
     */
    UPRIGHT,

    /**
     * As the camera delivered them, with the EXIF orientation that shows them as the preview did,
     * as phone cameras store them. Saves the turn's cost, for viewers that honour EXIF.
     */
    TAGGED,
}

/** The machine can't capture what was asked; [support] says why. Raised before anything is written. */
internal class CaptureUnsupportedException(
    /** Why: [EncoderSupport.Unsupported] or [EncoderSupport.NotImplemented]. */
    val support: EncoderSupport,
) : Exception(
    when (support) {
        is EncoderSupport.Unsupported -> support.message
        EncoderSupport.NotImplemented -> "The desktop doesn't encode this yet"
        is EncoderSupport.Supported -> "Supported"
    },
)

/** A picture encoded in memory, with what was decided making it. */
internal class EncodedStill(
    /** The file's bytes, EXIF included. */
    val bytes: ByteArray,
    /** The format. */
    val mimeType: MimeType,
    /** The stored width, in pixels. */
    val width: Int,
    /** The stored height, in pixels. */
    val height: Int,
    /** How to turn the stored pixels upright, as the EXIF says. */
    val orientation: MediaOrientation,
    /** How long encoding took, from the frame to the finished bytes, in nanoseconds. */
    val encodeNanos: Long,
    /** The EXIF written into it, for a picture processed from it to carry over. */
    val exif: ExifMetadata,
)

/** What a picture records about where and when it was taken. */
internal data class StillMetadata(
    /** When the frame was captured. */
    val capturedAt: Instant,
    /** The time zone it was captured in. */
    val zone: ZoneId = ZoneId.systemDefault(),
    /** The camera's maker, where the system names one. */
    val make: String? = null,
    /** The camera's name, where the system names one. */
    val model: String? = null,
    /** Where it was taken, or null to say nothing of it. */
    val location: GeoLocation? = null,
)

/**
 * Encodes camera frames as pictures, JPEG or PNG, through GStreamer: the frame's crop is kept,
 * turned and mirrored as the preview shows it (or tagged so, see [StillOrientation]), converted
 * and encoded, and EXIF goes in. The frame's memory is read where GStreamer keeps it.
 *
 * The pipeline is kept between pictures of the same kind, as a burst takes them, so each costs
 * only its conversion and encoding. [close] releases it. One picture is encoded at a time.
 */
internal class StillEncoder(
    /** The media runtime. */
    private val runtime: MediaRuntime,
    /** What the machine can encode. */
    private val catalog: EncoderCatalog = EncoderCatalog(runtime),
) : AutoCloseable {
    /** The pipeline of the last picture, kept for the next one of the same kind; guarded by this. */
    private var kept: KeptPipeline? = null

    /** Timestamps for the frames pushed into [kept], which go up by a frame each. */
    private var pushed = 0L

    /**
     * Encodes [frame], keeping [geometry]'s crop and showing it as [geometry] turns and mirrors
     * it, in [format], at JPEG [quality] (0 to 100; PNG is lossless).
     *
     * @throws CaptureUnsupportedException where the machine can't encode [format]
     */
    @Synchronized
    fun encode(
        frame: CameraFrame,
        format: StillFormat,
        geometry: CaptureGeometry,
        orientation: StillOrientation,
        metadata: StillMetadata,
        quality: Int = DEFAULT_QUALITY,
    ): EncodedStill {
        val started = System.nanoTime()
        val support = catalog.still(format)
        if (support !is EncoderSupport.Supported) throw CaptureUnsupportedException(support)
        val video = frame.format
            ?: throw IllegalArgumentException("Not a raw video frame: ${frame.sample.caps}")
        val crop = geometry.cropIn(video.width, video.height, even = false)
        val scaled = geometry.scaledSize(crop, even = false)
        val (direction, stored, tag) = when (orientation) {
            StillOrientation.UPRIGHT ->
                Triple(geometry.direction, geometry.upright(scaled), MediaOrientation.NORMAL)
            StillOrientation.TAGGED ->
                Triple(CaptureGeometry.IDENTITY, scaled, geometry.orientation)
        }
        // Full-range BT.601 YCbCr with chroma at the centre of each block, as JFIF decoders read
        // it: video's default limited range would show white as light grey.
        val jpeg = "video/x-raw,format=I420,colorimetry=1:4:0:0,chroma-site=jpeg ! " +
            "jpegenc quality=${quality.coerceIn(0, 100)}"
        val turn = when {
            // The GPU turns and converts a JPEG's frame in a quarter of the software's time on
            // Windows; a PNG's time is all zlib's, so it stays in software.
            format == StillFormat.JPEG && catalog.direct3d ->
                "d3d11upload ! d3d11convert video-direction=$direction ! " +
                    "video/x-raw(memory:D3D11Memory),format=I420 ! d3d11download"
            else -> "videoflip video-direction=$direction ! videoconvert"
        }
        val encoder = when (format) {
            StillFormat.JPEG -> jpeg
            else -> "video/x-raw,format=RGB ! pngenc"
        }
        val description = "appsrc name=in format=time ! videoconvert ! " +
            "${geometry.videocrop(crop, video.width, video.height)}" +
            "${geometry.videoscale(crop, scaled)} ! $turn ! $encoder ! " +
            "appsink name=out sync=false"
        val caps = frame.sample.caps

        val encoded = try {
            val pipeline = pipelineFor(description, caps)
            val pts = pushed++ * FRAME_NANOS
            val flow = runtime.pushRestamped(pipeline, "in", frame.sample, pts, FRAME_NANOS)
            check(flow == GstConstants.FLOW_OK) { "The encoder refused the frame: ${failure(pipeline)}" }
            val sample = pipeline.appSink("out").pull(TIMEOUT_NANOS)
                ?: throw IllegalStateException("Nothing was encoded: ${failure(pipeline)}")
            sample.use { it.read { data, size -> data.getByteArray(0, size.toInt()) } }
        } catch (t: Throwable) {
            discard()
            throw t
        }

        val exif = ExifMetadata(
            orientation = tag,
            width = stored.first,
            height = stored.second,
            capturedAt = metadata.capturedAt,
            zone = metadata.zone,
            make = metadata.make,
            model = metadata.model,
            compressedYCbCr = format == StillFormat.JPEG,
            location = metadata.location,
        )
        val tiff = ExifWriter.tiff(exif)
        val bytes = when (format) {
            StillFormat.JPEG -> ExifWriter.intoJpeg(encoded, tiff)
            else -> ExifWriter.intoPng(encoded, tiff)
        }
        return EncodedStill(
            bytes, format.mimeType, stored.first, stored.second, tag, System.nanoTime() - started,
            exif)
    }

    /** Releases the kept pipeline. The encoder can still be used; it builds another. */
    @Synchronized
    override fun close() = discard()

    /** The kept pipeline if it's for [description] and frames of [caps], else a new one. */
    private fun pipelineFor(description: String, caps: String): MediaPipeline {
        kept?.let { if (it.description == description && it.caps == caps) return it.pipeline }
        discard()
        val pipeline = runtime.pipeline(description)
        try {
            pipeline.set("in", "caps", caps)
            check(pipeline.play()) { "The encoder didn't start: ${failure(pipeline)}" }
        } catch (t: Throwable) {
            pipeline.close()
            throw t
        }
        kept = KeptPipeline(description, caps, pipeline)
        pushed = 0
        return pipeline
    }

    private fun discard() {
        kept?.pipeline?.close()
        kept = null
    }

    /** GStreamer's reason a pipeline failed, if it posted one. */
    private fun failure(pipeline: MediaPipeline): String =
        when (val end = pipeline.awaitEnd(0)) {
            is PipelineEnd.Failed -> listOfNotNull(end.message, end.details).joinToString(": ")
            else -> "no reason given"
        }

    /** A pipeline kept for the next picture of the same kind. */
    private class KeptPipeline(
        /** What it was built from. */
        val description: String,
        /** The caps of the frames it takes. */
        val caps: String,
        /** The pipeline, playing. */
        val pipeline: MediaPipeline,
    )

    companion object {
        /** JPEG's quality, as camera apps use by default: no visible loss, a third of 100's size. */
        const val DEFAULT_QUALITY = 95

        /** How long a picture may take to encode before it's given up on. */
        private const val TIMEOUT_NANOS = 10_000_000_000L

        /** The spacing of the timestamps pushed in, which only have to go up. */
        private const val FRAME_NANOS = 33_333_333L
    }
}

/** What a picture asks for. */
internal data class StillRequest(
    /** The format. */
    val format: StillFormat = StillFormat.JPEG,
    /** How the preview shows the frames, which the picture keeps to. */
    val geometry: CaptureGeometry = CaptureGeometry(),
    /** How the pixels are stored. */
    val orientation: StillOrientation = StillOrientation.UPRIGHT,
    /** JPEG's quality, 0 to 100. */
    val quality: Int = StillEncoder.DEFAULT_QUALITY,
    /** The camera's maker, for EXIF. */
    val make: String? = null,
    /** The camera's name, for EXIF. */
    val model: String? = null,
    /** Where the picture was taken, for EXIF's GPS fields, or null to say nothing of it. */
    val location: GeoLocation? = null,
)

/** A picture taken and encoded, not yet written. */
internal class TakenStill(
    /** The encoded picture. */
    val still: EncodedStill,
    /** When its frame was captured, on the capture clock. */
    val captureNanos: Long,
)

/** A picture taken and written. */
internal class StillResult(
    /** Where it was written, which the caller closes. */
    val media: Media,
    /** The stored width, in pixels. */
    val width: Int,
    /** The stored height, in pixels. */
    val height: Int,
    /** When the frame was captured, on the capture clock. */
    val captureNanos: Long,
    /** How long encoding took, in nanoseconds. */
    val encodeNanos: Long,
)

/**
 * Takes pictures from a live camera: the frame [frames] gives, which is the newest the camera has
 * shown unless the source has a high-resolution still branch of its own, encoded by [encoder]
 * and written by [io], which leaves nothing behind when the write fails or is cancelled.
 */
internal class StillCapture(
    /** The media runtime, whose clock dates each picture. */
    private val runtime: MediaRuntime,
    /**
     * The newest frame captured after the time it's given, retained for the caller; null when the
     * camera has none in time.
     */
    private val frames: suspend (afterNanos: Long) -> CameraFrame?,
    /** Encodes the pictures. */
    private val encoder: StillEncoder,
    /** Writes them. */
    private val io: MediaIo,
) {
    /** Takes pictures of the newest frame [hub] has, waiting up to [timeoutMillis] for one. */
    constructor(
        runtime: MediaRuntime,
        hub: FrameHub,
        encoder: StillEncoder,
        io: MediaIo,
        timeoutMillis: Long = FRAME_TIMEOUT_MILLIS,
    ) : this(runtime, { after -> hub.awaitNewer(after, timeoutMillis) }, encoder, io)

    /**
     * Takes a picture of the newest frame as [request] asks, encoded but not yet written.
     *
     * @throws CaptureUnsupportedException where the machine can't encode the format
     * @throws IllegalStateException where the camera gave no frame
     */
    suspend fun take(request: StillRequest = StillRequest()): TakenStill =
        take(frames(Long.MIN_VALUE) ?: throw IllegalStateException("The camera gave no frame"), request)

    /** Encodes [frame] as [request] asks, and closes it. */
    private suspend fun take(frame: CameraFrame, request: StillRequest): TakenStill {
        return frame.use {
            val takenAt = Instant.now().minusNanos(runtime.clockNanos() - it.captureNanos)
            val metadata = StillMetadata(
                takenAt, make = request.make, model = request.model, location = request.location)
            val still = withContext(Dispatchers.IO) {
                encoder.encode(
                    it, request.format, request.geometry, request.orientation, metadata,
                    request.quality)
            }
            TakenStill(still, it.captureNanos)
        }
    }

    /**
     * Takes a picture as [request] asks and writes it to [destination].
     *
     * @throws CaptureUnsupportedException where the machine can't encode the format, before
     *   anything is written
     * @throws IllegalStateException where the camera gave no frame
     * @throws com.xlythe.camera.compose.MediaException where writing failed, leaving nothing
     */
    suspend fun capture(
        destination: MediaDestination,
        request: StillRequest = StillRequest(),
        onProgress: (MediaProgress) -> Unit = {},
    ): StillResult {
        val taken = take(request)
        val still = taken.still
        val media = io.write(
            destination, still.mimeType, still.orientation, still.bytes.size.toLong(), onProgress,
        ) { writer -> writer.write(still.bytes, 0, still.bytes.size) }
        return StillResult(media, still.width, still.height, taken.captureNanos, still.encodeNanos)
    }

    /**
     * Takes a picture as [request] asks into a new file at [path], for a caller that writes its
     * destination itself. Nothing is left at [path] where it fails or is cancelled.
     */
    suspend fun captureTo(path: String, request: StillRequest = StillRequest()): TakenStill {
        val taken = take(request)
        writeNew(path, taken.still.bytes)
        return taken
    }

    /**
     * Takes up to [count] pictures in quick succession as [request] asks: one of each new frame
     * the camera delivers while the last is encoded, so no two are of the same frame. Ends early
     * where the camera stops giving frames; cancelling the collector ends it.
     */
    fun burst(count: Int, request: StillRequest = StillRequest()): Flow<TakenStill> = flow {
        var last = Long.MIN_VALUE
        repeat(count) { index ->
            // A camera that stops partway ends the burst with what it has.
            val frame = frames(last)
                ?: if (index == 0) throw IllegalStateException("The camera gave no frame") else return@flow
            last = frame.captureNanos
            emit(take(frame, request))
        }
    }

    private companion object {
        /** How long a picture waits for the camera's first frame, as just after it opens. */
        const val FRAME_TIMEOUT_MILLIS = 3_000L
    }
}

/**
 * Writes [bytes] into a new file at [path], replacing any there, and deletes it again where
 * writing fails or is cancelled, so nothing half-written is left.
 */
internal suspend fun writeNew(path: String, bytes: ByteArray) {
    val file = File(path)
    try {
        withContext(Dispatchers.IO) { file.writeBytes(bytes) }
    } catch (e: Throwable) {
        withContext(NonCancellable) { file.delete() }
        throw e
    }
}
