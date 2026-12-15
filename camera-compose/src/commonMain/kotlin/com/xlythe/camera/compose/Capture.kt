package com.xlythe.camera.compose

import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** How [CameraSession.takePicture] and [CameraSession.takeBurst] take a picture. */
public class PictureOptions(
    /** Whether the flash fires. Only [FlashMode.OFF] works on a camera without one. */
    public val flash: FlashMode = FlashMode.AUTO,
    /** How large the picture is. */
    public val quality: CaptureQuality = CaptureQuality.HIGH,
    /** Where the picture says it was taken: where the device is, by default. */
    public val location: CaptureLocation = CaptureLocation.Device,
)

/** How [CameraSession.startRecording] records a video. */
public class RecordingOptions(
    /**
     * Whether the video has sound, which needs a microphone and permission to use it. Without
     * sound, the video has no sound track at all, and the microphone isn't used.
     */
    public val audio: Boolean = true,
    /** How large the video's frames are. */
    public val quality: CaptureQuality = CaptureQuality.HIGH,
    /**
     * How long the video may run, not counting pauses, or null for as long as it's recorded.
     * The recording ends by itself there, as [Recording.stop] ends it.
     */
    public val maxDuration: Duration? = null,
    /**
     * How large the video's file may grow, in bytes, or null for as large as there's room for.
     * The recording ends by itself there, as [Recording.stop] ends it.
     */
    public val maxBytes: Long? = null,
    /** Where the video says it was taken: where the device is, by default. */
    public val location: CaptureLocation = CaptureLocation.Device,
) {
    init {
        require(maxDuration == null || maxDuration.isPositive()) { "A limit is longer than 0" }
        require(maxBytes == null || maxBytes > 0) { "A limit is larger than 0" }
    }
}

/** Whether the flash fires for a picture. */
public enum class FlashMode {
    /** Never. */
    OFF,

    /** Every time. */
    ON,

    /** Where the scene is too dark without it, as the camera judges. */
    AUTO,
}

/**
 * How large a picture or video is. Each is the camera's best attempt: where it can't reach the
 * size, it takes the next largest it can.
 */
public enum class CaptureQuality {
    /** 480 lines. */
    LOW,

    /** 720 lines. */
    MEDIUM,

    /** 1080 lines. */
    HIGH,

    /** The largest the camera offers: 2160 lines for a video, its largest picture size. */
    MAX,
}

/**
 * A recording under way, from [CameraSession.startRecording]. It runs until [stop], a limit in
 * its [RecordingOptions], or the camera closing or being interrupted ends it, and each of those
 * keeps what was recorded. [cancel] ends it and keeps nothing. Whichever comes first, [await]
 * says how it ended, once and the same way to every caller.
 *
 * Its methods may be called from any thread.
 */
public class Recording internal constructor(
    /** Where the commands go. */
    private val control: RecordingControl,
) {
    /** Where the recording stands, as it changes. */
    public val state: StateFlow<RecordingState>
        get() = control.state

    /** How far it has got, updated a few times a second while it records. */
    public val progress: StateFlow<RecordingProgress>
        get() = control.progress

    /**
     * Pauses the recording, returning once the camera has, so that [resume] carries on into the
     * same file with nothing of the pause in it. Does nothing unless it's recording.
     *
     * @throws CaptureException where the camera can't pause it, as [CameraCapabilities.pause]
     *  says.
     */
    public suspend fun pause(): Unit = control.pause()

    /** Resumes a paused recording into the same file. Does nothing unless it's paused. */
    public suspend fun resume(): Unit = control.resume()

    /**
     * Ends the recording and returns the video once its file is complete. Called again, or
     * after the recording has ended by itself, it returns the same video.
     *
     * @throws CaptureException where the recording failed or was cancelled.
     */
    public suspend fun stop(): Media = control.stop()

    /**
     * Ends the recording and deletes what it wrote, so it returns nothing: [await] then throws
     * [CaptureFailure.Cancelled]. Does nothing once the recording has ended.
     */
    public fun cancel(): Unit = control.cancel()

    /**
     * Waits for the recording to end, however it does, and returns the video.
     *
     * @throws CaptureException where the recording failed or was cancelled.
     */
    public suspend fun await(): Media = control.await()
}

/** Where a [Recording] stands. */
public enum class RecordingState {
    /** Recording. */
    RECORDING,

    /** Paused, and recording nothing until it's resumed. */
    PAUSED,

    /** Asked to end, or at a limit, and finishing its file. */
    STOPPING,

    /** Ended; [Recording.await] says how. */
    ENDED,
}

/** How far a [Recording] has got. */
@ConsistentCopyVisibility
public data class RecordingProgress internal constructor(
    /** How long it has recorded for, not counting pauses. */
    public val duration: Duration,
    /** How large its file has grown, in bytes. */
    public val bytesWritten: Long,
)

/** A picture or recording that failed, for [failure]. */
public class CaptureException internal constructor(
    /** What went wrong. */
    public val failure: CaptureFailure,
    cause: Throwable? = null,
) : Exception(failure.toString(), cause)

/**
 * Why a picture or recording failed. The first three say why the camera can't do it, as its
 * [Capability] does: an app that checks [CameraSessionState.Open.capabilities] first sees them
 * only where something changed in between.
 */
public sealed interface CaptureFailure {
    /** The camera can't, in any combination. */
    public data object Unsupported : CaptureFailure

    /** The library doesn't do this on this platform yet, though the camera may well be able to. */
    public data object NotImplemented : CaptureFailure

    /**
     * The camera can, but not now, for [reason]: a permission it needs, the system interrupting
     * it, or something else running beside it. A capture under way when the system interrupts
     * the camera fails this way too, except a recording, which ends and keeps what it recorded.
     */
    @ConsistentCopyVisibility
    public data class Unavailable internal constructor(
        /** What stands in the way, which says whether the app can do anything about it. */
        public val reason: UnavailableReason,
    ) : CaptureFailure

    /**
     * No camera was open, or it closed before the capture finished, as the app closing it or
     * opening another does. A recording ended this way keeps what it recorded instead.
     */
    public data object CameraClosed : CaptureFailure

    /**
     * A capture that can't run beside this one is under way: a recording, which runs one at a
     * time, or a burst, which takes the camera's pictures to itself until it ends. Pictures
     * aren't busy for each other: a second waits for the first.
     */
    public data object Busy : CaptureFailure

    /** The recording was cancelled, so nothing was kept. */
    public data object Cancelled : CaptureFailure

    /** Writing it failed, for [failure], and nothing was kept. */
    @ConsistentCopyVisibility
    public data class WriteFailed internal constructor(
        /** Why the write failed. */
        public val failure: MediaFailure,
    ) : CaptureFailure

    /** The platform reported an error with no other meaning here. */
    @ConsistentCopyVisibility
    public data class SystemError internal constructor(
        /** The platform's own error code, for logs. Its meaning differs between platforms. */
        public val code: Int,
    ) : CaptureFailure
}

/** What a capability that isn't [Capability.Supported] means for a capture that needs it. */
internal fun Capability<*>.failure(): CaptureFailure? = when (this) {
    is Capability.Supported -> null
    Capability.Unsupported -> CaptureFailure.Unsupported
    Capability.NotImplemented -> CaptureFailure.NotImplemented
    is Capability.Unavailable -> CaptureFailure.Unavailable(reason)
}
