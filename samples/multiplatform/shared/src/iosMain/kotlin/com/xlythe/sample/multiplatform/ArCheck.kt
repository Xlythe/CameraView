package com.xlythe.sample.multiplatform

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlythe.camera.compose.ArAnchor
import com.xlythe.camera.compose.ArPose
import com.xlythe.camera.compose.ArTracking
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.sqrt

/** A device-only check for the real ARKit adapter. It records no images or world coordinates. */
@Composable
internal fun ArCheck() {
    val session = rememberCameraSession()
    var status by remember { mutableStateOf("Waiting for camera access") }
    var marker by remember { mutableStateOf<Offset?>(null) }
    fun report(value: String) {
        status = value
        println("CameraView AR: $value")
    }
    LaunchedEffect(session) {
        try {
            if (session.requestPermission(Permission.CAMERA) != PermissionStatus.GRANTED) {
                report("Camera permission denied")
                return@LaunchedEffect
            }
            report("Opening camera...")
            val camera = withTimeoutOrNull(5_000) {
                session.cameras.first { cameras -> cameras.any { it.facing == CameraFacing.BACK } }
                    .first { it.facing == CameraFacing.BACK }
            }
            if (camera == null) {
                report("No back camera")
                return@LaunchedEffect
            }
            val open = session.open(camera.id) as? CameraSessionState.Open
            if (open == null || open.capabilities.ar !is Capability.Supported) {
                report("AR unavailable: ${open?.capabilities?.ar}")
                return@LaunchedEffect
            }
            val depth = open.capabilities.arDepth is Capability.Supported
            report("Move slowly, aiming at a textured surface. Depth supported: $depth")
            var frames = 0
            var anchored = 0
            var depths = 0
            var samples = 0
            var completed = false
            var initialCamera: ArPose? = null
            var initialAnchor: ArPose? = null
            var travel = 0f
            var drift = 0f
            session.runAr { ar ->
                var anchor: ArAnchor? = null
                try {
                    withTimeoutOrNull(45_000) {
                        ar.frame.filterNotNull().collect { frame ->
                            frames++
                            if (frame.depth != null) depths++
                            if (anchor == null && frame.tracking == ArTracking.TRACKING && frames % 5 == 0) {
                                val hit = ar.hitTest(Offset(0.5f, 0.5f))
                                if (hit != null) anchor = ar.addAnchor(hit.pose)
                            }
                            val tracked = frame.anchors.firstOrNull { it.anchor.id == anchor?.id }
                            val point = tracked?.framePoint
                            val placement = tracked?.pose
                            val pose = frame.camera
                            if (point != null && placement != null && pose != null) {
                                initialCamera = initialCamera ?: pose
                                initialAnchor = initialAnchor ?: placement
                                travel = maxOf(travel, distance(pose, initialCamera ?: pose))
                                drift = maxOf(drift, distance(placement, initialAnchor ?: placement))
                            }
                            marker = point
                            if (point != null) {
                                anchored++
                                if (frame.depth?.at(point) != null) samples++
                            }
                            if (frames % 30 == 1) {
                                report("${frame.tracking} · $frames frames · $anchored anchored · $samples depth samples")
                            }
                        }
                    }
                    completed = true
                } finally {
                    anchor?.let { ar.removeAnchor(it) }
                    marker = null
                }
            }
            val restored = withTimeoutOrNull(10_000) {
                session.state.first {
                    it is CameraSessionState.Open && it.capabilities.photo is Capability.Supported
                }
            } != null
            val result = when {
                !restored -> "Camera did not resume"
                !completed -> "Interrupted"
                anchored < 30 -> "Insufficient anchor observations"
                travel < 0.05f -> "Move farther after the marker appears"
                depth && samples == 0 -> "No depth at the anchor"
                else -> "Measurements ready for review"
            }
            report("$result. Frames: $frames, anchored: $anchored, " +
                "depth frames: $depths, samples: $samples, camera restored: $restored, " +
                "travel: ${(travel * 1000).toInt()} mm, drift: ${(drift * 1000).toInt()} mm")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report("AR error: ${e.message}")
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Viewfinder(session, Modifier.fillMaxSize()) {
            marker?.let { toView(it) }?.let { point ->
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(Color.Yellow, 14.dp.toPx(), point, style = Stroke(3.dp.toPx()))
                }
            }
        }
        BasicText(
            status,
            Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(16.dp)
                .background(Color.Black.copy(alpha = 0.7f)).padding(12.dp),
            style = TextStyle(Color.White, 16.sp),
        )
    }
}

private fun distance(a: ArPose, b: ArPose): Float {
    val dx = a.x - b.x
    val dy = a.y - b.y
    val dz = a.z - b.z
    return sqrt(dx * dx + dy * dy + dz * dz)
}
