package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.FileSystem
import platform.Foundation.NSUUID
import kotlin.coroutines.resume

/** How a picture is taken. */
internal class StillRequest(
    /** What it's encoded as. */
    val codec: PhotoCodec = PhotoCodec.JPEG,
    /** Whether the flash fires. */
    val flash: PhotoFlash = PhotoFlash.OFF,
    /** What the app adds to its metadata. */
    val metadata: CaptureMetadata = CaptureMetadata(),
    /**
     * The part of the frame to keep, in frame coordinates from (0, 0) at the top left of the
     * sensor's frame to (1, 1) at its bottom right, as the viewfinder's visible frame gives it;
     * null for all of it. Keeping part of it encodes the picture a second time.
     */
    val crop: Rect? = null,
    /**
     * The most pixels its shorter side may have, as the shared quality's lines say, or null for
     * the camera's own size. A smaller picture stays as it is; shrinking one encodes it again.
     */
    val lines: Int? = null,
    /** Whether the picture, taken as a JPEG, is written again as a PNG with the JPEG's EXIF. */
    val png: Boolean = false,
    /**
     * Whether the picture is a motion photo: a JPEG with its Live Photo movie's video after it,
     * cut to [crop] and turned as the picture is, as [PictureExtras.withClip] writes Google's
     * motion photos.
     */
    val motion: Boolean = false,
)

/** A picture taken: its file's bytes, and how to turn it upright. */
internal class TakenPicture(
    /** The file's bytes, metadata included. */
    val bytes: ByteArray,
    /** What it's written as. */
    val mimeType: MimeType,
    /** How to turn it upright, as its EXIF orientation says. */
    val orientation: MediaOrientation,
)

/** A picture of a burst, written into its file. */
internal class BurstShot(
    /** The file it was written to. */
    val path: String,
    /** How to turn it upright. */
    val orientation: MediaOrientation,
)

/** Why the camera couldn't take a picture or record, which #675's CaptureException will carry. */
internal sealed interface IosCaptureFailure {
    /** The camera can't do [what] now. */
    data class Unsupported(
        /** What it can't do, to say in a message. */
        val what: String,
    ) : IosCaptureFailure

    /** The recording ended before the camera's first frame was in it, so there's no file. */
    data object NothingRecorded : IosCaptureFailure

    /** ImageIO couldn't write the picture again, cut to the viewfinder. */
    data object EncodeFailed : IosCaptureFailure

    /** The camera failed it, with AVFoundation's error [code]. */
    data class CameraFailed(
        /** AVFoundation's error code. */
        val code: Long,
    ) : IosCaptureFailure
}

/** A picture or recording the camera couldn't take, for [failure]. */
internal class IosCaptureException(
    /** Why. */
    val failure: IosCaptureFailure,
) : Exception(failure.toString())

/**
 * Takes pictures with a camera's photo pipeline [output], turned and mirrored as [orientation]
 * says the preview is at that moment, and writes them through [io]. The pipeline encodes each
 * picture once, in the camera's hardware, and writes the app's metadata into it as it does, so a
 * picture's file is exactly what the camera made, unless it's cut to the viewfinder, shrunk or
 * drawn on by a look or overlays, each of which encodes it again.
 */
internal class IosStillCapture(
    /** The camera's photo pipeline. */
    private val output: PhotoOutput,
    /** How the preview turns and mirrors the camera's frames now. */
    private val orientation: () -> CaptureOrientation,
    /** Writes the files. */
    private val io: MediaIo = MediaIo(),
    /** The look and overlays the preview draws now, which each picture is drawn on by, or null for none. */
    private val effects: () -> CoreImageEffects? = { null },
) {
    /** What the camera's photo pipeline encodes pictures in now. */
    val codecs: Set<PhotoCodec>
        get() = output.codecs

    /** Whether the camera has a flash, which it then fires as a picture asks. */
    val canFlash: Boolean
        get() = PhotoFlash.ON in output.flashModes

    /** Where the camera takes Live Photos, which a motion photo is made from. */
    val livePhotos: LivePhotoSupport
        get() = output.livePhotos

    /**
     * Has the camera keep the moments around each picture for its movie, or stop, and returns
     * whether it does as asked. On the session queue, as it reconfigures the session.
     */
    fun setLivePhotos(enabled: Boolean, keepPreset: Boolean = false): Boolean =
        output.setLivePhotos(enabled, keepPreset)

    /** Why [request] can't be taken now, or null where it can. */
    fun unsupported(request: StillRequest): IosCaptureFailure? = when {
        request.codec !in output.codecs -> IosCaptureFailure.Unsupported("${request.codec} pictures")
        request.flash !in output.flashModes -> IosCaptureFailure.Unsupported("flash ${request.flash}")
        request.motion && (request.codec != PhotoCodec.JPEG || request.png) ->
            IosCaptureFailure.Unsupported("motion photos in ${request.codec}")
        else -> null
    }

    /**
     * Takes a picture as [request] says and returns its file's bytes. Cancelling gives it up:
     * AVFoundation can't stop a picture under way, so its bytes are dropped once they come.
     *
     * @throws IosCaptureException where the camera can't or doesn't take it.
     */
    suspend fun take(request: StillRequest): TakenPicture {
        unsupported(request)?.let { throw IosCaptureException(it) }
        val movie = if (request.motion) {
            (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "live-${NSUUID().UUIDString}.mov").toString()
        } else {
            null
        }
        val settings = PhotoSettings(request.codec, request.flash, orientation(), movie)
        // Read as the picture is asked for, so it's drawn on as the preview was then.
        val drawn = effects()
        val result = suspendCancellableCoroutine { continuation ->
            output.capture(settings, { camera -> photoMetadata(camera, request.metadata) }) {
                if (continuation.isActive) {
                    continuation.resume(it)
                } else {
                    // Given up: its movie, written after, goes with it.
                    (it as? PhotoResult.Taken)?.movie?.let { made -> LivePhotoClips.delete(made.path) }
                }
            }
        }
        try {
            return taken(result, request, drawn)
        } finally {
            (result as? PhotoResult.Taken)?.movie?.let { LivePhotoClips.delete(it.path) }
        }
    }

    /**
     * The picture [result] is, as [request] asks: cut, shrunk, drawn on by [drawn] or written
     * as a PNG where it says, and with its Live Photo movie's video after it as a motion photo's
     * clip, where it asked for one and the camera made the movie.
     */
    private suspend fun taken(result: PhotoResult, request: StillRequest, drawn: CoreImageEffects?): TakenPicture =
        when (result) {
            is PhotoResult.Taken -> {
                // The picture as it's stored, before its orientation turns it, lies as the
                // sensor's frame does, which the crop is in.
                val orientation = orientationOf(result.metadata)
                // A DNG is the sensor's whole frame, which nothing is cut from or drawn on.
                val bytes = if (request.codec == PhotoCodec.RAW ||
                    request.crop == null && request.lines == null && drawn == null
                ) {
                    result.bytes
                } else {
                    reshapedPicture(result.bytes.toNSData(), request.crop, request.lines, drawn, orientation)
                        ?.toByteArray()
                        ?: throw IosCaptureException(IosCaptureFailure.EncodeFailed)
                }
                // Cut and turned as the still is, so it shows what the preview did.
                val clip = result.movie?.let {
                    LivePhotoClips.clipOf(it.path, it.stillUs, request.crop, orientation)
                }
                if (request.png) {
                    val png = uprightPngOf(bytes.toNSData())
                        ?: throw IosCaptureException(IosCaptureFailure.EncodeFailed)
                    TakenPicture(
                        uprightPngWithExifOf(bytes, png.bytes.toByteArray(), png.width, png.height),
                        MimeType.PNG, MediaOrientation.NORMAL)
                } else if (clip != null) {
                    // A movie that couldn't be read leaves the picture a still alone.
                    TakenPicture(
                        PictureExtras.withClip(bytes, PictureExtras.read(bytes).xmp, clip),
                        request.codec.mimeType, orientation)
                } else {
                    TakenPicture(bytes, request.codec.mimeType, orientation)
                }
            }
            is PhotoResult.Failed ->
                throw IosCaptureException(IosCaptureFailure.CameraFailed(result.code))
        }

    /**
     * Takes a picture as [request] says and writes it to [destination], which holds nothing of
     * it should the picture or the write fail or be cancelled.
     */
    suspend fun capture(
        destination: MediaDestination,
        request: StillRequest,
        onProgress: (MediaProgress) -> Unit = {},
    ): Media {
        val picture = take(request)
        return io.write(
            destination, picture.mimeType, picture.orientation,
            picture.bytes.size.toLong(), onProgress,
        ) { it.write(picture.bytes, 0, picture.bytes.size) }
    }

    /**
     * Takes a picture into a new file at [path] and says how to turn it upright, as #675's
     * CameraCapture.takePicture does.
     */
    suspend fun takePicture(path: String, request: StillRequest): MediaOrientation =
        capture(MediaDestination.File(path), request).orientation

    /**
     * Takes up to [count] pictures one after another, each into a new file in [directory], and
     * emits each once it's written, as #675's CameraCapture.takeBurst does.
     */
    fun burst(directory: String, count: Int, request: StillRequest): Flow<BurstShot> = flow {
        val extension = (if (request.png) MimeType.PNG else request.codec.mimeType).extension
        for (index in 0 until count) {
            val path = "${directory.trimEnd('/')}/burst-$index.$extension"
            emit(BurstShot(path, takePicture(path, request)))
        }
    }
}
