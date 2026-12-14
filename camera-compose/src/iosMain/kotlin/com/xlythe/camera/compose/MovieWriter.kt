package com.xlythe.camera.compose

/** A video codec a recording's frames are encoded in. */
internal enum class VideoCodec(
    /** Its name, to say in a message. */
    val label: String,
) {
    /** H.264, which every iPhone and iPad encodes. */
    H264("H.264"),

    /** HEVC, which devices with a hardware HEVC encoder encode, from iOS 11. */
    HEVC("HEVC"),
}

/** A recording's sound track, as the microphone gives it and AAC encodes it. */
internal data class AudioTrackFormat(
    /** Sample frames a second. */
    val sampleRate: Int,
    /** Channels: 1 or 2. */
    val channels: Int,
    /** AAC's bit rate, in bits a second. */
    val bitRate: Int = if (channels > 1) 128_000 else 64_000,
)

/** What a recording's file holds. */
internal class MovieFormat(
    /** Each frame's width, as the camera hands it over, already turned. */
    val width: Int,
    /** Each frame's height. */
    val height: Int,
    /** The frames' codec. */
    val codec: VideoCodec,
    /** The frames' average bit rate, in bits a second. */
    val bitRate: Int,
    /** The frame rate the camera streams at, for the encoder's rate control. */
    val frameRate: Double,
    /** The sound track, or null for a video without one. */
    val audio: AudioTrackFormat?,
    /** Where it was recorded, written as the file's location, or null. */
    val location: CaptureLocation?,
    /**
     * Whether buffers come live from a camera, which drops what the encoder isn't ready for,
     * rather than from a source that waits for it, as the tests' does.
     */
    val realTime: Boolean,
)

/**
 * A recording's muxer and encoders, writing one movie file: [AvfMovieWriter] is AVFoundation's
 * AVAssetWriter, and the recorder's tests stand a fake in its place. Called from one thread at a
 * time, under the recording's lock.
 */
internal interface MovieWriter {
    /** Starts the file, with its timeline's zero at 0. False where AVFoundation refuses. */
    fun start(): Boolean

    /**
     * Appends a frame stamped in the file's time. False where it wasn't taken: the encoder
     * wasn't ready, which drops a live frame, or the writer has failed.
     */
    fun appendVideo(buffer: MediaBuffer): Boolean

    /** Appends a run of sound stamped in the file's time. False where it wasn't taken. */
    fun appendAudio(buffer: MediaBuffer): Boolean

    /** AVFoundation's error code once the writer has failed, else null. */
    val errorCode: Long?

    /** The bytes in the file so far, as the file system says. */
    val bytesWritten: Long

    /**
     * Finishes the file, and calls [done] once, from any thread, with null once it's complete
     * or the error code where finishing failed.
     */
    fun finish(done: (errorCode: Long?) -> Unit)

    /** Gives the file up. The caller deletes it. */
    fun cancel()
}

/** Makes the writers for recordings, and says what they can encode. */
internal interface MovieWriters {
    /** Whether this device encodes [codec]. */
    fun supports(codec: VideoCodec): Boolean

    /** A writer of a file at [path] holding [format], or null where AVFoundation refuses one. */
    fun create(path: String, format: MovieFormat): MovieWriter?
}
