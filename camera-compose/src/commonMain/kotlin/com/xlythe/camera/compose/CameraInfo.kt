package com.xlythe.camera.compose

import kotlin.jvm.JvmInline

/**
 * Names one camera, and names it the same way each time the app runs and each time the camera is
 * plugged back in, so an app can save the camera its user picked and open it again later. It is
 * the platform's own identifier, as an opaque string.
 */
@JvmInline
public value class CameraId(
    /** The platform's identifier, to save and to build a [CameraId] from again. */
    public val value: String,
)

/** One camera the system has, as discovery reports it. */
@ConsistentCopyVisibility
public data class CameraInfo internal constructor(
    /** The camera's identifier, which stays the same across launches and reconnects. */
    public val id: CameraId,
    /** Which way the camera points, which decides whether its preview mirrors. */
    public val facing: CameraFacing,
    /**
     * The name the system gives the camera, such as a webcam's model, for an app's own camera
     * picker. Null where the system names none: Android names no camera.
     */
    public val name: String?,
    /**
     * The lenses the camera switches between as it zooms, in increasing zoom ratio. A camera
     * with a single lens has one, at a zoom ratio of 1.
     */
    public val lenses: List<CameraLens>,
    /** The formats the camera can stream on its own, for an app to choose one to open it in. */
    public val formats: List<CameraFormat>,
) {
    init {
        require(lenses.isNotEmpty()) { "A camera has at least one lens" }
        require(lenses.zipWithNext().all { (a, b) -> a.zoomRatio < b.zoomRatio }) {
            "Lenses are in increasing zoom ratio"
        }
    }
}

/** Which way a camera points. */
public enum class CameraFacing {
    /** Towards the user, as a phone's selfie camera or a laptop's built-in camera does. */
    FRONT,

    /** Away from the user, as a phone's main camera does. */
    BACK,

    /**
     * Wherever its user points it, as a USB webcam or a phone used as a computer's camera can
     * be. The system doesn't know which way.
     */
    EXTERNAL,
}

/**
 * One physical lens behind a camera. A phone's back camera is often a group of them, between
 * which the system switches as the camera zooms, so that one camera covers every focal length.
 */
@ConsistentCopyVisibility
public data class CameraLens internal constructor(
    /**
     * The zoom ratio at which the camera switches to this lens. 1 is the camera's main lens, so
     * an ultra-wide sits below 1 and a telephoto above, as on Android; a platform that counts
     * from its widest lens has its ratios divided by the main lens's.
     */
    public val zoomRatio: Float,
)

/** A resolution and the frame rates a camera can stream it at. */
@ConsistentCopyVisibility
public data class CameraFormat internal constructor(
    /** The size of each frame, as the sensor reads it, before any rotation for display. */
    public val resolution: Resolution,
    /**
     * The frame rate ranges the camera runs this resolution at, in frames per second. A range
     * lets the camera slow down in low light; a range of one value holds the rate fixed.
     */
    public val frameRates: List<ClosedFloatingPointRange<Float>>,
)

/** A size in pixels. */
@ConsistentCopyVisibility
public data class Resolution internal constructor(
    /** The width in pixels. */
    public val width: Int,
    /** The height in pixels. */
    public val height: Int,
)
