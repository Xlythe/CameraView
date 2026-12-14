package com.xlythe.camera.compose

/** Where a camera session stands. */
public sealed interface CameraSessionState {
    /** No camera is open: none has been asked for, or the last one was closed. */
    public data object Closed : CameraSessionState

    /** [camera] is opening. */
    @ConsistentCopyVisibility
    public data class Opening internal constructor(
        /** The camera being opened. */
        public val camera: CameraInfo,
    ) : CameraSessionState

    /** [camera] is streaming [format]. */
    @ConsistentCopyVisibility
    public data class Open internal constructor(
        /** The open camera. */
        public val camera: CameraInfo,
        /** The format it streams, which the platform chose where the app named none. */
        public val format: CameraFormat,
        /** What it can do in this combination, as permissions stand now. */
        public val capabilities: CameraCapabilities,
    ) : CameraSessionState

    /**
     * [camera] is open, but the system has stopped it for [reason]. It streams again by itself
     * when the reason ends, with nothing for the app to do.
     */
    @ConsistentCopyVisibility
    public data class Interrupted internal constructor(
        /** The open camera. */
        public val camera: CameraInfo,
        /** The format it streams once it's given back. */
        public val format: CameraFormat,
        /**
         * What it can do, with everything it could otherwise do [Capability.Unavailable] until
         * the interruption ends, so that controls can stay in place and show why they're off.
         */
        public val capabilities: CameraCapabilities,
        /** Why the system stopped the camera. */
        public val reason: InterruptionReason,
    ) : CameraSessionState

    /**
     * [camera] couldn't open, or stopped and won't stream again by itself. Opening it again is
     * up to the app.
     */
    @ConsistentCopyVisibility
    public data class Failed internal constructor(
        /** The camera asked for, which may not exist. */
        public val camera: CameraId,
        /** What went wrong. */
        public val failure: CameraFailure,
    ) : CameraSessionState
}

/** Why a camera couldn't open, or stopped for good. */
public sealed interface CameraFailure {
    /**
     * The app has no permission to use the camera, which stands at [status]. Opening checks this
     * first: where cameras are listed only once permission is granted, an app without it would
     * otherwise see [NotFound].
     */
    @ConsistentCopyVisibility
    public data class PermissionDenied internal constructor(
        /** Where the permission stands, which says whether asking for it can help. */
        public val status: PermissionStatus,
    ) : CameraFailure

    /** The system has no camera with this identifier now. */
    public data object NotFound : CameraFailure

    /** Another app, or the most cameras the system can run at once, holds the camera. */
    public data object InUse : CameraFailure

    /** The camera went away, as a webcam does when it's unplugged. */
    public data object Disconnected : CameraFailure

    /** The format asked for isn't one the camera lists. */
    public data object UnsupportedFormat : CameraFailure

    /** The platform reported an error with no other meaning here. */
    @ConsistentCopyVisibility
    public data class SystemError internal constructor(
        /** The platform's own error code, for logs. Its meaning differs between platforms. */
        public val code: Int,
    ) : CameraFailure
}

/** Why the system has stopped a camera for a while. */
public enum class InterruptionReason {
    /** The app is in the background, where the platform doesn't let it use the camera. */
    BACKGROUND,

    /** Another app has taken the camera and will give it back. */
    IN_USE_BY_ANOTHER_APP,

    /** The app shares the screen with other apps, where the platform doesn't let it use the camera. */
    MULTITASKING,

    /** The device is too hot, or short of power, to run the camera. */
    SYSTEM_PRESSURE,

    /**
     * No [Viewfinder] shows the camera, on a platform that runs a camera only into one on
     * screen, as Android does. It streams again once a viewfinder shows its session.
     */
    NOT_SHOWN,

    /** The system stopped the camera for a reason this library doesn't name. */
    OTHER,
}
