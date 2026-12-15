package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Writes edited pictures: the picture a capture returned, with [PictureEdits], as a new picture,
 * leaving the original alone.
 *
 * What comes through:
 * - **Resolution.** The edit is made at the picture's full resolution. A picture too large to
 *   edit in the memory the app has fails rather than being made smaller.
 * - **Metadata.** Everything the original's EXIF says, its place included, with the picture
 *   marked upright and its new size. A thumbnail the original carries is made again from the
 *   edited picture.
 * - **Cancellation.** Cancelling the call writes nothing, as any failure does.
 */
public class PictureExporter internal constructor(
    /** What reads, edits and writes pictures on this platform. */
    private val platform: PicturePlatform,
) {
    /**
     * The formats this platform writes edited pictures in: JPEG and PNG everywhere, and HEIF
     * ([MimeType.HEIC]) where the system has an encoder for it.
     */
    public suspend fun formats(): Set<MimeType> = platform.formats()

    /**
     * Writes [media], a picture, edited as [edits] say, to [destination], and returns the new
     * picture.
     *
     * @param format the format to write, one of [formats]; null for the picture's own format
     *     where it's one of them, otherwise JPEG
     * @param quality from 0 to 100, for a format that loses detail to be smaller
     * @throws MediaException with [MediaFailure.NotFound] where the picture can't be found,
     *     [MediaFailure.NotImplemented] for a format this platform doesn't write or a picture it
     *     can't read, and [MediaFailure.IoError] for a picture that's damaged or too large to edit
     */
    public suspend fun export(
        media: Media,
        edits: PictureEdits,
        destination: MediaDestination,
        format: MimeType? = null,
        quality: Int = DEFAULT_QUALITY,
    ): Media {
        require(quality in 0..100) { "Quality is 0 to 100, not $quality" }
        val formats = platform.formats()
        val written = when {
            format != null -> format.also { if (it !in formats) throw MediaException(MediaFailure.NotImplemented) }
            media.mimeType in formats -> media.mimeType
            else -> MimeType.JPEG
        }
        val source = media.source ?: throw MediaException(MediaFailure.NotFound)
        platform.io.asFile(source, media.mimeType, media.orientation).use { file ->
            val path = (file.source as MediaSource.File).path
            if (platform.io.sizeOf(path) == null) throw MediaException(MediaFailure.NotFound)
            return platform.export(path, media.mimeType, media.orientation, edits, destination, written, quality)
        }
    }
}

/** The quality a format that loses detail is written at unless asked otherwise. */
private const val DEFAULT_QUALITY = 95

/** The platform's picture exporter, for this composition. */
@Composable
public fun rememberPictureExporter(): PictureExporter {
    val platform = rememberPicturePlatform()
    return remember(platform) { PictureExporter(platform) }
}

/** What reads, edits and writes pictures on a platform. */
internal interface PicturePlatform {
    /** Reads media as a file, and writes the edited pictures. */
    val io: MediaIo

    /** The size of the stored picture at [path], from its header. */
    suspend fun storedSize(path: String, mimeType: MimeType): IntSize

    /**
     * The stored pixels of the picture at [path], not turned as its metadata says, decoded no
     * smaller than covers [size] where the decoder can skip detail, or whole where [size] is null.
     */
    suspend fun decode(path: String, mimeType: MimeType, size: IntSize?): ImageBitmap

    /** The formats this platform writes. */
    suspend fun formats(): Set<MimeType>

    /** Frees [picture]'s pixels at once, where the platform keeps them outside the heap. */
    fun release(picture: ImageBitmap) {}

    /** Writes the picture at [path] with [edits] to [destination] in [format]. */
    suspend fun export(
        path: String,
        mimeType: MimeType,
        orientation: MediaOrientation,
        edits: PictureEdits,
        destination: MediaDestination,
        format: MimeType,
        quality: Int,
    ): Media
}

/**
 * Exports as iOS and the desktop do: the picture decoded whole, edited by [PictureRenderer] as the
 * preview draws it, and encoded with the original's metadata by [encode].
 */
internal suspend fun PicturePlatform.exportByRendering(
    path: String,
    mimeType: MimeType,
    orientation: MediaOrientation,
    edits: PictureEdits,
    destination: MediaDestination,
    format: MimeType,
    quality: Int,
    availableBytes: Long,
    encode: suspend (edited: ImageBitmap) -> ByteArray,
): Media {
    val stored = storedSize(path, mimeType)
    val output = PictureRenderer.outputSize(stored, orientation, edits)
    // The decoded picture, the edited one and the encoder's copy of it, four bytes a pixel.
    val needed = BYTES_PER_PIXEL * (stored.area + 2 * output.area)
    if (needed > availableBytes) {
        throw MediaException(
            MediaFailure.IoError,
            IllegalStateException("A ${stored.width}x${stored.height} picture needs $needed bytes; $availableBytes are free"),
        )
    }
    val context = currentCoroutineContext()
    val bytes = try {
        val decoded = decode(path, mimeType, null)
        val edited = try {
            context.ensureActive()
            PictureRenderer.render(decoded, orientation, edits, opaque = format != MimeType.PNG)
        } finally {
            release(decoded)
        }
        try {
            context.ensureActive()
            encode(edited)
        } finally {
            release(edited)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: MediaException) {
        throw e
    } catch (e: Exception) {
        throw MediaException(MediaFailure.IoError, e)
    }
    context.ensureActive()
    return io.write(destination, format, MediaOrientation.NORMAL, totalBytes = bytes.size.toLong()) { writer ->
        writer.write(bytes, 0, bytes.size)
    }
}

/** Pixels times four. */
private const val BYTES_PER_PIXEL = 4L

/** The pixels in a size. */
private val IntSize.area: Long get() = width.toLong() * height

/** The platform's picture reading and writing, which tests replace. */
internal val LocalPicturePlatform: ProvidableCompositionLocal<PicturePlatform?> = staticCompositionLocalOf { null }

/** The picture platform the composition provides, or this platform's own. */
@Composable
internal fun rememberPicturePlatform(): PicturePlatform = LocalPicturePlatform.current ?: rememberPlatformPictures()

/** This platform's own picture reading and writing. */
@Composable
internal expect fun rememberPlatformPictures(): PicturePlatform
