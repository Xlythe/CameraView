package com.xlythe.camera.compose

/** A permission the camera needs from the user or the system. */
public enum class Permission {
    /** Using the camera at all. */
    CAMERA,

    /** Recording sound with a video. */
    MICROPHONE,
}

/**
 * Where a permission stands. The states differ in what the app can do next, which is what the
 * platforms' own states map onto.
 */
public enum class PermissionStatus {
    /** Granted. */
    GRANTED,

    /**
     * Not granted, and asking may show the system's prompt: the user hasn't answered yet, or on
     * Android has said no but can still be asked again.
     */
    REQUESTABLE,

    /** The user has said no, and only the system's settings can change that now. */
    DENIED,

    /**
     * A policy forbids it, such as parental controls or a device administrator, so neither the
     * app nor the user can change it.
     */
    RESTRICTED,
}
