package com.xlythe.camera.compose

import android.os.Handler
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import com.xlythe.view.camera.ArAnchor as CameraViewAnchor
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.ar.ArFrameData
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * camera-view's AR behind the shared API. camera-view runs AR on the camera2 API whichever
 * backend the app chose, since only camera2 can share a camera with ARCore, and gives the camera
 * back to that backend once AR ends: so AR runs the same on every backend.
 *
 * [enter] and [exit] put the view into AR and take it out, as the provider does so that the
 * camera's reopen is no news to the session. Everything on the view runs on the main thread.
 */
internal class CameraViewAr(
    /** The view AR runs in. */
    private val view: CameraView,
    /** Puts the view into AR, telling [CameraView.ArListener]; false where it won't start. */
    private val enter: (CameraView.ArListener) -> Boolean,
    /** Takes the view out of AR. */
    private val exit: () -> Unit,
) : PlatformAr {
    override fun start(listener: ArListener): RunningAr = onMain {
        val running = Running(listener)
        view.setArFrameListener(running)
        val started = enter(CameraView.ArListener { tracking ->
            if (tracking == CameraView.ArTracking.STOPPED) listener.onStopped()
        })
        if (!started) {
            view.setArFrameListener(null)
            throw IllegalStateException("AR won't start on this camera now")
        }
        running
    }

    /** One run of AR, from [start] to [stop]. */
    private inner class Running(
        /** Who hears of AR's frames. */
        private val listener: ArListener,
    ) : RunningAr, ArFrameData.Listener {
        /** The anchors placed, by camera-view's handle on each. Guarded by itself. */
        private val anchors = mutableMapOf<CameraViewAnchor, ArAnchor>()

        /** The id the next anchor takes. Guarded by [anchors]. */
        private var nextId = 1L

        /** The last depth handed on, kept while no newer one comes. Render thread. */
        private var depth: ArDepth? = null

        override fun onArFrame(frame: ArFrameData) {
            val tracked = mutableListOf<TrackedAnchor>()
            val known = synchronized(anchors) { anchors.toList() }
            val matrix = FloatArray(16)
            for ((handle, anchor) in known) {
                if (handle.isDetached) continue
                if (!handle.getModelMatrix(matrix)) {
                    tracked += TrackedAnchor(anchor, null, null)
                    continue
                }
                val point = frame.cameraPose?.let { pose ->
                    frame.intrinsics?.let { projectToFrame(pose, it, matrix[12], matrix[13], matrix[14]) }
                }
                tracked += TrackedAnchor(anchor, ArPose.fromMatrix(matrix), point)
            }
            val millimetres = frame.depthMillimetres
            val last = depth
            val newDepth = when {
                millimetres == null -> null
                last != null && last.timestampNanos == frame.depthTimestampNanos -> last
                else -> depthInFrame(
                    frame.depthTimestampNanos, frame.depthWidth, frame.depthHeight, millimetres,
                    frame.bufferToTexture)
            }
            depth = newDepth
            listener.onFrame(
                ArFrame(
                    timestampNanos = frame.timestampNanos,
                    tracking = ArTracking.valueOf(frame.tracking.name),
                    camera = frame.cameraPose?.let(ArPose::fromMatrix),
                    anchors = tracked,
                    depth = newDepth,
                ))
        }

        override suspend fun hitTest(framePoint: Offset): ArHit? = withContext(Dispatchers.Main) {
            // Frame coordinates count down from the top; camera-view's buffer counts up.
            view.hitTestArSurface(framePoint.x, 1f - framePoint.y)?.let { hit ->
                ArHit(
                    ArPose.fromMatrix(hit.pose), hit.distance,
                    when (hit.surface) {
                        ArFrameData.SURFACE_HORIZONTAL -> ArSurface.HORIZONTAL_PLANE
                        ArFrameData.SURFACE_VERTICAL -> ArSurface.VERTICAL_PLANE
                        else -> ArSurface.POINT
                    })
            }
        }

        override suspend fun addAnchor(pose: ArPose): ArAnchor? = withContext(Dispatchers.Main) {
            val handle = view.addArAnchorAt(
                floatArrayOf(pose.x, pose.y, pose.z, pose.qx, pose.qy, pose.qz, pose.qw))
                ?: return@withContext null
            synchronized(anchors) { ArAnchor(nextId++).also { anchors[handle] = it } }
        }

        override fun removeAnchor(anchor: ArAnchor) {
            val handle = synchronized(anchors) {
                anchors.entries.firstOrNull { it.value == anchor }?.key?.also { anchors.remove(it) }
            }
            handle?.detach()
        }

        override fun stop() = onMain {
            view.setArFrameListener(null)
            exit()
        }
    }
}

/** Runs [action] on the main thread, waiting for it from any other. */
private fun <T> onMain(action: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return action()
    val result = AtomicReference<Result<T>>()
    val done = CountDownLatch(1)
    Handler(Looper.getMainLooper()).post {
        result.set(runCatching(action))
        done.countDown()
    }
    done.await()
    return result.get().getOrThrow()
}
