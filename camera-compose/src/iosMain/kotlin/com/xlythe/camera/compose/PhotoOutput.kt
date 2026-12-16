package com.xlythe.camera.compose

/** What a picture is encoded as by the camera's own photo pipeline. */
internal enum class PhotoCodec(
    /** What the picture's file is. */
    val mimeType: MimeType,
) {
    /** JPEG, which every camera takes. */
    JPEG(MimeType.JPEG),

    /** HEIF with HEVC inside, which cameras with a hardware HEVC encoder take. */
    HEIF(MimeType.HEIC),

    /** A DNG of the sensor's own readings, which cameras that list a RAW pixel format take. */
    RAW(MimeType.DNG),
}

/** Whether the flash fires for a picture, as AVFoundation's flash modes say. */
internal enum class PhotoFlash {
    /** Never. */
    OFF,

    /** Every time. */
    ON,

    /** Where the scene is too dark without it, as the camera judges. */
    AUTO,
}

/**
 * How a camera's frames are turned and mirrored on their way out, as its preview shows them: the
 * values the preview's AVCaptureConnection holds, which every output's connection takes too.
 */
internal data class CaptureOrientation(
    /**
     * AVCaptureVideoOrientation's raw value: 1 portrait, 2 portrait upside down, 3 landscape
     * with the home button on the right, 4 landscape with it on the left.
     */
    val videoOrientation: Long,
    /** Whether the frames are mirrored, as a front camera's preview is. */
    val mirrored: Boolean,
)

/** How one picture is taken. */
internal class PhotoSettings(
    /** What it's encoded as. */
    val codec: PhotoCodec,
    /** Whether the flash fires. */
    val flash: PhotoFlash,
    /** How it's turned and mirrored: as the preview is when it's taken. */
    val orientation: CaptureOrientation,
    /**
     * Where its Live Photo movie is written, a QuickTime file of the moments around it, or null
     * for a still alone. Only while [PhotoOutput.setLivePhotos] has them on.
     */
    val movie: String? = null,
)

/**
 * A camera's photo pipeline, in plain values and calls: [AvfPhotoOutput] is AVFoundation's
 * AVCapturePhotoOutput, and the tests stand an ImageIO encoder in its place, since the simulator
 * has no camera to take a picture with.
 */
internal interface PhotoOutput {
    /** The codecs the camera encodes pictures in now; empty until it's in a running session. */
    val codecs: Set<PhotoCodec>

    /** The flash modes the camera takes now: only [PhotoFlash.OFF] where it has no flash. */
    val flashModes: Set<PhotoFlash>

    /**
     * Where the camera takes Live Photos, which AVFoundation allows only in some presets and
     * formats, as it said when the session was configured.
     */
    val livePhotos: LivePhotoSupport

    /**
     * Has the camera keep the moments around each picture for a Live Photo movie, or stop, and
     * returns whether it does as asked. Turning them either way reconfigures the session, which
     * pauses its frames for a moment; where [livePhotos] is [LivePhotoSupport.PHOTO_PRESET], it
     * also moves the session to the photo preset while they're on, and back after unless
     * [keepPreset] says to stay, which changes the format the camera streams. Called on the
     * session queue.
     */
    fun setLivePhotos(enabled: Boolean, keepPreset: Boolean = false): Boolean

    /**
     * Takes a picture as [settings] say, and calls [done] once, from any thread, with its file's
     * bytes or why it failed. [metadata] turns the camera's own metadata for the picture, as
     * ImageIO's property dictionary, into the file's: what it returns is written in place of it.
     */
    fun capture(
        settings: PhotoSettings,
        metadata: (Map<Any?, Any?>) -> Map<Any?, Any?>,
        done: (PhotoResult) -> Unit,
    )

    /** Takes the output out of its session. Pictures under way still finish. */
    fun release()
}

/** Where a camera takes Live Photos. */
internal enum class LivePhotoSupport {
    /** In the session's preset or format as it is. */
    NOW,

    /** In the photo preset, which the session moves to while they're on and back from after. */
    PHOTO_PRESET,

    /** In the photo preset, but not in the format the app opened the camera in. */
    NOT_IN_FORMAT,

    /** Nowhere. */
    NEVER,
}

/** How a picture came out. */
internal sealed interface PhotoResult {
    /** It was taken and encoded into [bytes], whose metadata is [metadata]. */
    class Taken(
        /** The file's bytes. */
        val bytes: ByteArray,
        /** The metadata written into them, as ImageIO's property dictionary. */
        val metadata: Map<Any?, Any?>,
        /** Its Live Photo movie, where one was asked for and the camera made it, or null. */
        val movie: LiveMovie? = null,
    ) : PhotoResult

    /** The camera failed it, with AVFoundation's error [code]. */
    class Failed(
        /** AVFoundation's error code, or another framework's where it failed first. */
        val code: Long,
    ) : PhotoResult
}

/** A picture's Live Photo movie, as AVFoundation wrote it. */
internal class LiveMovie(
    /** The QuickTime file, which the picture's taker deletes. */
    val path: String,
    /** Where in the movie's timeline the still is shown, in microseconds. */
    val stillUs: Long,
)
