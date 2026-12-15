package com.xlythe.camera.compose

import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

/**
 * Where a picture or video goes. Each says who owns the result: the app, once a write succeeds,
 * for everything but [Temporary], whose file the library owns until [Media.close]. A write that
 * fails or is cancelled leaves nothing behind in any of them.
 */
public sealed interface MediaDestination {
    /**
     * A file at [path], which the app names and owns once it's written. The library writes beside
     * it and moves the finished file into place, so the path never holds a partial file, and a
     * file already there is replaced only by a complete one. Windows doesn't replace a file
     * that's open unless it was opened to allow that, so there the write can fail with
     * [MediaFailure.AccessDenied], leaving the file as it was.
     */
    public class File(
        /** The file's path, in the platform's form. */
        public val path: String,
    ) : MediaDestination

    /** Memory: the bytes come back as [MediaSource.Memory]. */
    public data object Memory : MediaDestination

    /**
     * A file the library makes in the system's temporary folder, and deletes when the [Media]
     * it returns is closed. For media the app shows or sends and then lets go of. Close it once
     * nothing reads the file: Windows doesn't delete a file that's open, so it would stay in the
     * temporary folder.
     */
    public data object Temporary : MediaDestination

    /**
     * Bytes in order to [sink], which the app owns: it closes whatever is behind the sink, and
     * discards what the sink was given if the write fails. A stream can't be sought, so a video,
     * which goes back to its start once it's finished, is written to a temporary file first and
     * the file streamed afterwards.
     */
    public class Stream(
        /** Where the bytes go. */
        public val sink: MediaSink,
    ) : MediaDestination

    /** The system's shared photo and video library, such as Photos or the gallery. */
    public data object Library : MediaDestination
}

/** Takes the bytes of a [MediaDestination.Stream], in order. */
public fun interface MediaSink {
    /**
     * Takes the next [chunk], which is the sink's to keep. The next call waits until this one
     * returns, so a sink that suspends holds the write back.
     */
    public suspend fun write(chunk: ByteArray)
}

/** Where a picture or video is read from. */
public sealed interface MediaSource {
    /** A file at [path]. */
    public class File(
        /** The file's path, in the platform's form. */
        public val path: String,
    ) : MediaSource

    /** [bytes] in memory, which the library reads and doesn't change. */
    public class Memory(
        /** The media's bytes. */
        public val bytes: ByteArray,
    ) : MediaSource

    /**
     * Bytes from [chunks], read once and in order. A stream can't be sought, so reading a video
     * from one, which needs seeking, copies it to a temporary file first.
     */
    public class Stream(
        /** The media's bytes, in order. */
        public val chunks: Flow<ByteArray>,
    ) : MediaSource

    /** An item in the system's shared photo and video library. */
    public class Library(
        /** The item. */
        public val reference: LibraryReference,
    ) : MediaSource
}

/**
 * Names an item in the system's shared photo and video library in the platform's own terms, as
 * an opaque string an app can save: a content URI on Android, an asset's local identifier in
 * Photos, a file's path on the desktop.
 */
@JvmInline
public value class LibraryReference(
    /** The platform's identifier, to save and to build a [LibraryReference] from again. */
    public val value: String,
)

/**
 * A picture or video once written: where to read it back, and what it is. Closing it releases
 * what the library owns, which is a [MediaDestination.Temporary] file; media elsewhere stays.
 */
public class Media internal constructor(
    /**
     * Where to read it back, or null for a [MediaDestination.Stream], whose bytes went to the
     * app's sink.
     */
    public val source: MediaSource?,
    /** What kind of media it is. */
    public val mimeType: MimeType,
    /** How to turn it upright for display. */
    public val orientation: MediaOrientation,
    /** Deletes a temporary file, or null where the library owns nothing. */
    private val release: (() -> Unit)?,
) : AutoCloseable {
    /** Releases what the library owns. Closing it again does nothing. */
    override fun close() {
        release?.invoke()
    }
}

/**
 * A kind of media, as its MIME type names it. Its constructor takes any type, for media of a
 * kind the constants don't name.
 */
@JvmInline
public value class MimeType(
    /** The MIME type, such as `image/jpeg`. */
    public val value: String,
) {
    public companion object {
        /** A JPEG picture. */
        public val JPEG: MimeType = MimeType("image/jpeg")

        /** A HEIF picture, as cameras write it. */
        public val HEIC: MimeType = MimeType("image/heic")

        /** A PNG picture, which an edited picture is written as to keep it lossless or transparent. */
        public val PNG: MimeType = MimeType("image/png")

        /** A RAW picture, in Adobe's DNG. */
        public val DNG: MimeType = MimeType("image/x-adobe-dng")

        /** An MP4 video. */
        public val MP4: MimeType = MimeType("video/mp4")

        /** A QuickTime video, which AVFoundation records by default. */
        public val QUICKTIME: MimeType = MimeType("video/quicktime")
    }
}

/**
 * How to turn stored pixels upright for display: rotate them clockwise by [rotationDegrees],
 * then mirror them left to right if [isMirrored]. The eight values are EXIF's orientations, in
 * the order of their tag values, 1 to 8, which video's rotation and Apple's image orientation
 * share.
 */
public enum class MediaOrientation(
    /** How far to rotate the pixels clockwise: 0, 90, 180 or 270. */
    public val rotationDegrees: Int,
    /** Whether to mirror them left to right after the rotation. */
    public val isMirrored: Boolean,
) {
    /** Upright as stored. */
    NORMAL(0, false),

    /** Mirrored left to right. */
    FLIP_HORIZONTAL(0, true),

    /** Upside down. */
    ROTATE_180(180, false),

    /** Mirrored top to bottom. */
    FLIP_VERTICAL(180, true),

    /** Mirrored about the top-left to bottom-right diagonal. */
    TRANSPOSE(90, true),

    /** Turned a quarter anticlockwise, as a phone held upright stores a picture. */
    ROTATE_90(90, false),

    /** Mirrored about the top-right to bottom-left diagonal. */
    TRANSVERSE(270, true),

    /** Turned a quarter clockwise. */
    ROTATE_270(270, false),
}

/** How far a write has got. */
@ConsistentCopyVisibility
public data class MediaProgress internal constructor(
    /** The bytes written so far. */
    public val bytesWritten: Long,
    /** The bytes there are to write, or null where the size isn't known until the end. */
    public val totalBytes: Long?,
)

/** A read or write of media that failed, for [failure]. */
public class MediaException internal constructor(
    /** What went wrong. */
    public val failure: MediaFailure,
    cause: Throwable? = null,
) : Exception(failure.toString(), cause)

/** Why a read or write of media failed. */
public sealed interface MediaFailure {
    /** The storage is full. */
    public data object StorageFull : MediaFailure

    /**
     * The app may not write or read there, the storage is read-only, or, on Windows, the file
     * is open.
     */
    public data object AccessDenied : MediaFailure

    /** The file read from, or the folder written into, doesn't exist. */
    public data object NotFound : MediaFailure

    /**
     * The library doesn't do this on this platform yet, as with the shared library before a
     * platform's issue adds it. The platform itself may well be able to.
     */
    public data object NotImplemented : MediaFailure

    /** Any other error reading or writing. */
    public data object IoError : MediaFailure
}
