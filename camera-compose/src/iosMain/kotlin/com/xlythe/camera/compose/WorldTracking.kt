@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreVideo.CVPixelBufferRef

/**
 * The part of ARKit that AR on iOS uses, in plain values and calls: [ArKitWorld] is ARKit itself,
 * and the tests stand a fake in its place, since the simulator has no world tracking. Matrices
 * are 4x4 and column-major, as ARKit's are; image points are fractions of the captured image as
 * the sensor reads it, from its top left.
 */
internal interface WorldTracking {
    /** Whether the device follows the world with its back camera. */
    val isSupported: Boolean

    /** Whether it also measures how far away the scene is, as a LiDAR scanner does. */
    val isDepthSupported: Boolean

    /**
     * Starts following the world, measuring depth where [depth] says, in the video format whose
     * shape comes closest to [aspectRatio] (width over height, as the sensor reads it). Reports
     * to [listener] until the result is stopped. Null where it won't start. Takes the back camera,
     * so the app's own capture session has to have stopped.
     */
    fun start(depth: Boolean, aspectRatio: Float, listener: WorldListener): WorldSession?
}

/** What ARKit reports, on a queue of its own. */
internal interface WorldListener {
    /** ARKit followed another frame. */
    fun onFrame(frame: WorldFrame)

    /** ARKit stopped for good, as it does when it fails. Nothing is reported after. */
    fun onFailed()
}

/** ARKit while it follows the world, from any thread. */
internal interface WorldSession {
    /**
     * The nearest surface under the point at [x] and [y] of the newest frame's image: a plane
     * ARKit has found first, and otherwise one it estimates there. Null where there's none.
     */
    fun raycast(x: Float, y: Float): WorldHit?

    /** Starts keeping [transform] where it is, and returns what tells it apart from the rest. */
    fun addAnchor(transform: FloatArray): String

    /** Stops keeping the anchor [id] names. */
    fun removeAnchor(id: String)

    /** Stops following the world, lets go of every anchor and hands the camera back. */
    fun stop()
}

/** One frame ARKit followed, valid only while [WorldListener.onFrame] runs. */
internal class WorldFrame(
    /** When the camera took it, in nanoseconds on the host clock. */
    val timestampNanos: Long,
    /** How ARKit followed it. */
    val tracking: ArTracking,
    /** Where the camera was: x along the image's rows, y up it, looking down -z. */
    val cameraTransform: FloatArray,
    /** The camera's {fx, fy, cx, cy}, in pixels of the image, cy from its top. */
    val intrinsics: FloatArray,
    /** The image's width, as the sensor reads it. */
    val imageWidth: Int,
    /** The image's height. */
    val imageHeight: Int,
    /** Where each anchor is now, by the name [WorldSession.addAnchor] gave it. */
    val anchors: Map<String, FloatArray>,
    /** How far away the scene is, or null where nothing measured it. */
    val depth: WorldDepth?,
    /** The image, YUV as the camera captures it, or null in a test. */
    val image: CVPixelBufferRef?,
)

/** How far away the scene is across a frame, in the image's own rows and columns. */
internal class WorldDepth(
    /** Columns. */
    val width: Int,
    /** Rows. */
    val height: Int,
    /** Metres along the view direction, row by row from the top; 0 or less, or NaN, where unknown. */
    val metres: FloatArray,
)

/** A surface ARKit found under a point. */
internal class WorldHit(
    /** Where the point lies on it, its y along the surface's normal. */
    val transform: FloatArray,
    /** What ARKit knows of the surface. */
    val surface: ArSurface,
)
