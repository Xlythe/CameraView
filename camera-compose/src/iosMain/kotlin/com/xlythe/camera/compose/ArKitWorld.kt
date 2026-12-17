@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.xlythe.camera.compose

import kotlin.experimental.ExperimentalNativeApi
import kotlin.math.abs
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.cValue
import kotlinx.cinterop.get
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.cinterop.vectorOf
import platform.ARKit.ARAnchor
import platform.ARKit.ARCamera
import platform.ARKit.ARFrame
import platform.ARKit.ARFrameSemanticSceneDepth
import platform.ARKit.ARPlaneAnchor
import platform.ARKit.ARPlaneDetectionHorizontal
import platform.ARKit.ARPlaneDetectionVertical
import platform.ARKit.ARRaycastResult
import platform.ARKit.ARRaycastTarget
import platform.ARKit.ARRaycastTargetAlignment
import platform.ARKit.ARSession
import platform.ARKit.ARSessionDelegateProtocol
import platform.ARKit.ARTrackingState
import platform.ARKit.ARTrackingStateReason
import platform.ARKit.ARVideoFormat
import platform.ARKit.ARWorldTrackingConfiguration
import platform.CoreGraphics.CGPointMake
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.darwin.NSObject
import platform.darwin.dispatch_queue_create
import platform.darwin.simd_float3x3
import platform.darwin.simd_float4x4

/**
 * ARKit's world tracking, on the back camera: planes found as they're seen, horizontal and
 * vertical, and LiDAR scene depth where the device has it. Each session reports on a queue of its
 * own, and keeps a strong hold on its delegate, which ARKit holds weakly.
 */
internal object ArKitWorld : WorldTracking {
    override val isSupported: Boolean
        get() = ARWorldTrackingConfiguration.isSupported()

    override val isDepthSupported: Boolean
        get() = isSupported &&
            ARWorldTrackingConfiguration.supportsFrameSemantics(ARFrameSemanticSceneDepth)

    override fun start(depth: Boolean, aspectRatio: Float, listener: WorldListener): WorldSession? {
        if (!isSupported) return null
        val configuration = ARWorldTrackingConfiguration()
        configuration.planeDetection = ARPlaneDetectionHorizontal or ARPlaneDetectionVertical
        closestFormat(aspectRatio)?.let { configuration.videoFormat = it }
        if (depth && isDepthSupported) configuration.frameSemantics = ARFrameSemanticSceneDepth
        val session = ARSession()
        val delegate = Delegate(listener)
        session.delegate = delegate
        session.delegateQueue = dispatch_queue_create(AR_QUEUE, null)
        session.runWithConfiguration(configuration)
        return Session(session, delegate)
    }

    /**
     * ARKit's video format whose shape comes closest to [aspectRatio], the first ARKit lists of
     * those, which is its own choice where several are as close.
     */
    private fun closestFormat(aspectRatio: Float): ARVideoFormat? =
        ARWorldTrackingConfiguration.supportedVideoFormats.filterIsInstance<ARVideoFormat>()
            .minByOrNull { format ->
                format.imageResolution.useContents { abs(width / height - aspectRatio) }
            }

    /** One ARKit session, and the delegate it reports through. */
    private class Session(
        /** ARKit's session. */
        private val session: ARSession,
        /** Held here, as ARKit holds its delegate weakly. */
        private val delegate: Delegate,
    ) : WorldSession {
        /** Guards [anchors]. */
        private val lock = NSLock()

        /** Every anchor added, by its name. */
        private val anchors = mutableMapOf<String, ARAnchor>()

        override fun raycast(x: Float, y: Float): WorldHit? {
            val frame = session.currentFrame ?: return null
            val point = CGPointMake(x.toDouble(), y.toDouble())
            for (target in RAYCAST_TARGETS) {
                val query = frame.raycastQueryFromPoint(
                    point, target, ARRaycastTargetAlignment.ARRaycastTargetAlignmentAny)
                val hit = session.raycast(query).firstOrNull() as? ARRaycastResult ?: continue
                val surface = when (hit.targetAlignment) {
                    ARRaycastTargetAlignment.ARRaycastTargetAlignmentHorizontal ->
                        ArSurface.HORIZONTAL_PLANE
                    ARRaycastTargetAlignment.ARRaycastTargetAlignmentVertical ->
                        ArSurface.VERTICAL_PLANE
                    else -> ArSurface.POINT
                }
                return WorldHit(matrixOf(hit.worldTransform), surface)
            }
            return null
        }

        override fun addAnchor(transform: FloatArray): String {
            val anchor = ARAnchor(transform = simdOf(transform))
            val id = anchor.identifier.UUIDString
            locked { anchors[id] = anchor }
            session.addAnchor(anchor)
            return id
        }

        override fun removeAnchor(id: String) {
            locked { anchors.remove(id) }?.let { session.removeAnchor(it) }
        }

        override fun stop() {
            delegate.stopped = true
            session.pause()
            session.delegate = null
            locked { anchors.clear() }
        }

        private inline fun <T> locked(block: () -> T): T {
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }
    }

    /** Hands ARKit's frames and failure to [listener]. */
    private class Delegate(
        /** Who hears. */
        private val listener: WorldListener,
    ) : NSObject(), ARSessionDelegateProtocol {
        /** Whether the session has been stopped, after which nothing is passed on. */
        @kotlin.concurrent.Volatile
        var stopped = false

        override fun session(session: ARSession, didUpdateFrame: ARFrame) {
            if (stopped) return
            listener.onFrame(frameOf(didUpdateFrame))
        }

        override fun session(session: ARSession, didFailWithError: NSError) {
            if (stopped) return
            stopped = true
            listener.onFailed()
        }
    }

    /** [frame] in plain values, its image passed on as it is. */
    private fun frameOf(frame: ARFrame): WorldFrame {
        val camera = frame.camera
        val (width, height) = camera.imageResolution.useContents { width.toInt() to height.toInt() }
        val anchors = frame.anchors.filterIsInstance<ARAnchor>()
            .filter { it !is ARPlaneAnchor }
            .associate { it.identifier.UUIDString to matrixOf(it.transform) }
        return WorldFrame(
            timestampNanos = (frame.timestamp * 1e9).toLong(),
            tracking = trackingOf(camera),
            cameraTransform = matrixOf(camera.transform),
            intrinsics = intrinsicsOf(camera.intrinsics),
            imageWidth = width,
            imageHeight = height,
            anchors = anchors,
            depth = frame.sceneDepth?.depthMap?.let(::depthOf),
            image = frame.capturedImage,
        )
    }

    /** How ARKit says [camera] is tracking, as the shared states put it. */
    private fun trackingOf(camera: ARCamera): ArTracking = when (camera.trackingState) {
        ARTrackingState.ARTrackingStateNormal -> ArTracking.TRACKING
        ARTrackingState.ARTrackingStateLimited -> when (camera.trackingStateReason) {
            ARTrackingStateReason.ARTrackingStateReasonExcessiveMotion -> ArTracking.EXCESSIVE_MOTION
            ARTrackingStateReason.ARTrackingStateReasonInsufficientFeatures ->
                ArTracking.INSUFFICIENT_FEATURES
            else -> ArTracking.INITIALIZING
        }
        else -> ArTracking.INITIALIZING
    }

    /** A depth map of 32-bit floats in metres, copied out. */
    private fun depthOf(map: CVPixelBufferRef): WorldDepth? {
        CVPixelBufferLockBaseAddress(map, kCVPixelBufferLock_ReadOnly)
        try {
            val width = CVPixelBufferGetWidth(map).toInt()
            val height = CVPixelBufferGetHeight(map).toInt()
            val rowBytes = CVPixelBufferGetBytesPerRow(map).toInt()
            val base = CVPixelBufferGetBaseAddress(map)?.reinterpret<ByteVar>() ?: return null
            if (width <= 0 || height <= 0) return null
            val metres = FloatArray(width * height)
            for (row in 0 until height) {
                val values = (base + row * rowBytes)!!.reinterpret<FloatVar>()
                for (column in 0 until width) metres[row * width + column] = values[column]
            }
            return WorldDepth(width, height, metres)
        } finally {
            CVPixelBufferUnlockBaseAddress(map, kCVPixelBufferLock_ReadOnly)
        }
    }

    /** What a raycast looks for, in order: planes ARKit has found, then ones it estimates. */
    private val RAYCAST_TARGETS = listOf(
        ARRaycastTarget.ARRaycastTargetExistingPlaneGeometry,
        ARRaycastTarget.ARRaycastTargetEstimatedPlane,
    )

    /** The label of the queue ARKit reports on, as a crash report shows it. */
    private const val AR_QUEUE = "com.xlythe.camera.compose.ar"
}

/** [matrix]'s 16 values, column by column. */
private fun matrixOf(matrix: CValue<simd_float4x4>): FloatArray = matrix.useContents {
    FloatArray(16) { columns[it / 4].value.getFloatAt(it % 4) }
}

/** The 16 values of a column-major matrix as simd lays them out. */
private fun simdOf(matrix: FloatArray): CValue<simd_float4x4> = cValue {
    for (column in 0 until 4) {
        columns[column].value = vectorOf(
            matrix[column * 4], matrix[column * 4 + 1], matrix[column * 4 + 2], matrix[column * 4 + 3])
    }
}

/** A camera's {fx, fy, cx, cy} in pixels, from its intrinsic matrix, column-major. */
private fun intrinsicsOf(matrix: CValue<simd_float3x3>): FloatArray = matrix.useContents {
    floatArrayOf(
        columns[0].value.getFloatAt(0),
        columns[1].value.getFloatAt(1),
        columns[2].value.getFloatAt(0),
        columns[2].value.getFloatAt(1),
    )
}
