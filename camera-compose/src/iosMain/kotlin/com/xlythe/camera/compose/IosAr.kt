@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.concurrent.Volatile
import kotlin.math.sqrt
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSLock

/** Where AR's images show while AR runs: the open camera's viewfinder. */
internal interface ArViewfinder {
    /** Shows the images [frames] hands over, over the camera's own preview. Any thread. */
    fun showAr(frames: EffectFrames)

    /** Takes AR's images away, showing the camera's own preview again. Any thread. */
    fun hideAr()
}

/**
 * ARKit behind the shared AR, on one open camera. ARKit runs the back camera itself, so AR stops
 * the camera's own capture session on the session [queue] before ARKit starts, and starts it
 * again once ARKit has let the camera go: the same camera, handed from AVFoundation's session to
 * ARKit's and back. Meanwhile the viewfinder shows ARKit's images over the stopped session's
 * preview, in the video format ARKit has closest to the camera's own shape, so a point keeps its
 * place in frame coordinates.
 *
 * ARKit's camera and its images share one space: x along the image's rows as the sensor reads
 * them, y up it, looking down -z, which is how the shared API describes a frame. Its world has y
 * up against gravity and its origin where AR started, also as the shared API does.
 */
internal class IosAr(
    /** ARKit, or a test's stand-in. */
    private val world: WorldTracking,
    /** The session queue, where the camera's session is stopped and started. */
    private val queue: SerialQueue,
    /** Width over height of the camera's frames, as the sensor reads them. */
    private val aspectRatio: () -> Float,
    /** Stops the camera's session, on the queue; false where the camera has closed. */
    private val pauseCamera: () -> Boolean,
    /** Starts the camera's session again, on the queue, unless the camera has closed. */
    private val resumeCamera: () -> Unit,
    /** Where AR's images show, or null where nothing shows the camera yet. */
    private val viewfinder: () -> ArViewfinder?,
) : PlatformAr {
    override fun start(listener: ArListener): RunningAr {
        val running = Running(listener)
        queue.async { running.begin() }
        return running
    }

    /** One run of AR, from [start] to [stop]. */
    private inner class Running(
        /** Who hears of AR's frames. */
        private val listener: ArListener,
    ) : RunningAr, WorldListener, EffectFrames {
        /** ARKit's session, once it runs. Written on the queue. */
        @Volatile
        private var session: WorldSession? = null

        /** Whether [stop] has been called, or AR has ended on its own. */
        @Volatile
        private var stopped = false

        /** Whether the camera's own session is stopped for AR. The queue's. */
        private var cameraPaused = false

        /** Where AR's images are shown, once they are. The queue's. */
        private var shownIn: ArViewfinder? = null

        /** Who draws ARKit's images in the viewfinder, while it does. */
        @Volatile
        private var images: FrameListener? = null

        /**
         * Where the camera was in the newest frame, for hit tests to measure from, or null while
         * ARKit isn't tracking, when hit tests and anchors find nothing.
         */
        @Volatile
        private var trackedCamera: FloatArray? = null

        /** Guards [anchors] and [nextId]. */
        private val lock = NSLock()

        /** ARKit's name for each anchor placed. */
        private val anchors = mutableMapOf<ArAnchor, String>()

        /** The id the next anchor takes. */
        private var nextId = 1L

        /** Hands the camera to ARKit. On the queue. */
        fun begin() {
            if (stopped) return
            if (!pauseCamera()) {
                end()
                listener.onStopped()
                return
            }
            cameraPaused = true
            val started = world.start(world.isDepthSupported, aspectRatio(), this)
            if (started == null) {
                end()
                listener.onStopped()
                return
            }
            session = started
            // A stop called meanwhile ends it next, from the queue.
            shownIn = viewfinder()?.also { it.showAr(this) }
        }

        override fun stop() {
            stopped = true
            queue.async { end() }
        }

        /** Stops ARKit and hands the camera back to its own session. On the queue. */
        private fun end() {
            shownIn?.hideAr()
            shownIn = null
            session?.stop()
            session = null
            if (cameraPaused) {
                cameraPaused = false
                resumeCamera()
            }
        }

        override fun onFrame(frame: WorldFrame) {
            if (stopped) return
            frame.image?.let { image -> images?.onFrame(image, frame.timestampNanos, null, FrameDetails()) }
            trackedCamera = frame.cameraTransform.takeIf { frame.tracking == ArTracking.TRACKING }
            listener.onFrame(arFrameOf(frame, lockedAnchors()))
        }

        override fun onFailed() {
            if (stopped) return
            stopped = true
            queue.async { end() }
            listener.onStopped()
        }

        override suspend fun hitTest(framePoint: Offset): ArHit? {
            val camera = trackedCamera ?: return null
            val hit = session?.raycast(framePoint.x, framePoint.y) ?: return null
            return hitOf(hit, camera)
        }

        override suspend fun addAnchor(pose: ArPose): ArAnchor? {
            if (trackedCamera == null) return null
            val session = session ?: return null
            val id = session.addAnchor(pose.toMatrix())
            return locked { ArAnchor(nextId++).also { anchors[it] = id } }
        }

        override fun removeAnchor(anchor: ArAnchor) {
            locked { anchors.remove(anchor) }?.let { session?.removeAnchor(it) }
        }

        override fun startEffects(listener: FrameListener): Boolean {
            images = listener
            return true
        }

        override fun stopEffects() {
            images = null
        }

        private fun lockedAnchors(): List<Pair<ArAnchor, String>> = locked { anchors.toList() }

        private inline fun <T> locked(block: () -> T): T {
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }
    }
}

/**
 * [frame] as the shared API reports it, with each of [anchors] (ours, by ARKit's name for it)
 * where ARKit has it now. The camera and the anchors have no pose while ARKit isn't tracking.
 */
internal fun arFrameOf(frame: WorldFrame, anchors: List<Pair<ArAnchor, String>>): ArFrame {
    val tracked = frame.tracking == ArTracking.TRACKING
    val intrinsics = floatArrayOf(
        frame.intrinsics[0] / frame.imageWidth,
        frame.intrinsics[1] / frame.imageHeight,
        frame.intrinsics[2] / frame.imageWidth,
        frame.intrinsics[3] / frame.imageHeight,
        0f,
    )
    val placed = anchors.map { (anchor, id) ->
        val transform = frame.anchors[id]?.takeIf { tracked }
        TrackedAnchor(
            anchor,
            transform?.let(ArPose::fromMatrix),
            transform?.let {
                projectToFrame(frame.cameraTransform, intrinsics, it[12], it[13], it[14])
            },
        )
    }
    return ArFrame(
        timestampNanos = frame.timestampNanos,
        tracking = frame.tracking,
        camera = if (tracked) ArPose.fromMatrix(frame.cameraTransform) else null,
        anchors = placed,
        depth = frame.depth?.let { depthOf(it, frame) },
    )
}

/**
 * [depth] as the shared API reports it. ARKit's depth map and its image are both the whole width
 * the sensor reads, centred, so where their shapes differ, as a 4:3 depth map does over a 16:9
 * image, the map reaches past the image's top and bottom.
 */
internal fun depthOf(depth: WorldDepth, frame: WorldFrame): ArDepth {
    val imageShape = frame.imageWidth.toFloat() / frame.imageHeight
    val depthShape = depth.width.toFloat() / depth.height
    // How much taller the map is than the image, in heights of the image.
    val taller = imageShape / depthShape
    val bounds = when {
        taller > 1f -> {
            val past = (taller - 1f) / 2f
            Rect(0f, -past, 1f, 1f + past)
        }
        taller < 1f -> {
            val past = (1f / taller - 1f) / 2f
            Rect(-past, 0f, 1f + past, 1f)
        }
        else -> Rect(0f, 0f, 1f, 1f)
    }
    val source = depth.metres
    val metres = FloatArray(source.size)
    for (i in source.indices) {
        val value = source[i]
        metres[i] = if (value > 0f && value.isFinite()) value else 0f
    }
    return ArDepth(frame.timestampNanos, depth.width, depth.height, bounds, metres)
}

/** [hit] as the shared API reports it, its distance from a camera at [cameraTransform]. */
internal fun hitOf(hit: WorldHit, cameraTransform: FloatArray): ArHit {
    val dx = hit.transform[12] - cameraTransform[12]
    val dy = hit.transform[13] - cameraTransform[13]
    val dz = hit.transform[14] - cameraTransform[14]
    return ArHit(ArPose.fromMatrix(hit.transform), sqrt(dx * dx + dy * dy + dz * dz), hit.surface)
}
