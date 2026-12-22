package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AR on a session's camera, from [CameraSession.runAr] until that returns: the platform's AR
 * follows the device through the room, finds surfaces under points of the frame, and keeps
 * anchors where they were put as the device moves.
 *
 * The world is in metres, with y pointing up against gravity and the origin where AR started.
 * A camera looks down its own -z, with +x towards the right of the frame and +y towards its top,
 * as the sensor reads the frame; so a world point comes out in the same frame coordinates
 * [ViewfinderScope.toView] maps.
 *
 * Calls after AR has ended do nothing: a hit test finds nothing and an anchor isn't placed.
 */
public class ArSession internal constructor(
    /** The run this session belongs to. */
    private val run: ArRun,
) {
    /** Written by the platform's thread, from [ArRun.onFrame]. */
    internal val mutableFrame = MutableStateFlow<ArFrame?>(null)

    /** Written by the platform's thread and the session's loop. */
    internal val mutableTracking = MutableStateFlow(ArTracking.INITIALIZING)

    /** The newest frame AR has followed, or null before the first. */
    public val frame: StateFlow<ArFrame?> = mutableFrame.asStateFlow()

    /** How AR is following the device now; [ArTracking.STOPPED] once AR has ended. */
    public val tracking: StateFlow<ArTracking> = mutableTracking.asStateFlow()

    /**
     * The nearest surface AR has found under [framePoint], in frame coordinates: a floor, a wall
     * or a table it has seen, or a point it has measured. Null while it isn't
     * [ArTracking.TRACKING], where nothing is under the point, and once AR has ended.
     */
    public suspend fun hitTest(framePoint: Offset): ArHit? =
        run.running?.takeUnless { run.ended }?.hitTest(framePoint)

    /**
     * Starts keeping [pose] where it is in the room, as AR learns more of it, which each
     * [ArFrame.anchors] then says. Null while AR isn't [ArTracking.TRACKING], and once it has
     * ended. AR lets go of every anchor as it ends.
     */
    public suspend fun addAnchor(pose: ArPose): ArAnchor? =
        run.running?.takeUnless { run.ended }?.addAnchor(pose)

    /** Stops keeping [anchor], which costs AR a little on every frame. */
    public fun removeAnchor(anchor: ArAnchor) {
        if (!run.ended) run.running?.removeAnchor(anchor)
    }

    override fun toString(): String = "ArSession(${tracking.value})"
}

/** How well AR is following the device through the room. */
public enum class ArTracking {
    /** The camera's pose, every anchor and the depth are current. */
    TRACKING,

    /** Starting or recovering, which takes a moment of moving the device slowly. */
    INITIALIZING,

    /** Too dark to see the room by. */
    INSUFFICIENT_LIGHT,

    /** Moving too fast to follow. */
    EXCESSIVE_MOTION,

    /** Pointed at something too plain to follow, such as a blank wall up close. */
    INSUFFICIENT_FEATURES,

    /** AR has ended: [CameraSession.runAr] returned, or the camera closed or was lost. */
    STOPPED,
}

/** One frame AR has followed. */
public class ArFrame internal constructor(
    /** When the camera took the frame, on the clock [CameraFrame.timestampNanos] uses. */
    public val timestampNanos: Long,
    /** How AR followed this frame. Anything but [ArTracking.TRACKING] leaves [camera] null. */
    public val tracking: ArTracking,
    /** Where the camera was in the world, or null where AR doesn't know. */
    public val camera: ArPose?,
    /** Every anchor AR keeps, as it stood in this frame. */
    public val anchors: List<TrackedAnchor>,
    /** How far away the scene is across the frame, or null where nothing measured it. */
    public val depth: ArDepth?,
) {
    override fun toString(): String =
        "ArFrame(at $timestampNanos, $tracking, ${anchors.size} anchors, depth ${depth != null})"
}

/**
 * A place and a way of facing in the world: a translation in metres and a rotation as a unit
 * quaternion.
 */
@ConsistentCopyVisibility
public data class ArPose internal constructor(
    /** Metres along the world's x. */
    public val x: Float,
    /** Metres along the world's y, which points up. */
    public val y: Float,
    /** Metres along the world's z. */
    public val z: Float,
    /** The rotation's x. */
    public val qx: Float,
    /** The rotation's y. */
    public val qy: Float,
    /** The rotation's z. */
    public val qz: Float,
    /** The rotation's w, its real part. */
    public val qw: Float,
) {
    /**
     * The transform from the pose's space into the world's, 4x4 and column-major, as a renderer
     * multiplies it: `projection * view * model`.
     */
    public fun toMatrix(): FloatArray {
        val xx = qx * qx
        val yy = qy * qy
        val zz = qz * qz
        val xy = qx * qy
        val xz = qx * qz
        val yz = qy * qz
        val wx = qw * qx
        val wy = qw * qy
        val wz = qw * qz
        return floatArrayOf(
            1 - 2 * (yy + zz), 2 * (xy + wz), 2 * (xz - wy), 0f,
            2 * (xy - wz), 1 - 2 * (xx + zz), 2 * (yz + wx), 0f,
            2 * (xz + wy), 2 * (yz - wx), 1 - 2 * (xx + yy), 0f,
            x, y, z, 1f,
        )
    }

    internal companion object {
        /**
         * The pose a column-major 4x4 rigid transform describes, as ARKit's transforms and
         * ARCore's matrices are.
         */
        fun fromMatrix(m: FloatArray): ArPose {
            require(m.size >= 16) { "A matrix is 16 floats, not ${m.size}" }
            val trace = m[0] + m[5] + m[10]
            val qw: Float
            val qx: Float
            val qy: Float
            val qz: Float
            when {
                trace > 0f -> {
                    val s = kotlin.math.sqrt(trace + 1f) * 2f
                    qw = 0.25f * s
                    qx = (m[6] - m[9]) / s
                    qy = (m[8] - m[2]) / s
                    qz = (m[1] - m[4]) / s
                }
                m[0] > m[5] && m[0] > m[10] -> {
                    val s = kotlin.math.sqrt(1f + m[0] - m[5] - m[10]) * 2f
                    qw = (m[6] - m[9]) / s
                    qx = 0.25f * s
                    qy = (m[4] + m[1]) / s
                    qz = (m[8] + m[2]) / s
                }
                m[5] > m[10] -> {
                    val s = kotlin.math.sqrt(1f + m[5] - m[0] - m[10]) * 2f
                    qw = (m[8] - m[2]) / s
                    qx = (m[4] + m[1]) / s
                    qy = 0.25f * s
                    qz = (m[9] + m[6]) / s
                }
                else -> {
                    val s = kotlin.math.sqrt(1f + m[10] - m[0] - m[5]) * 2f
                    qw = (m[1] - m[4]) / s
                    qx = (m[8] + m[2]) / s
                    qy = (m[9] + m[6]) / s
                    qz = 0.25f * s
                }
            }
            return ArPose(m[12], m[13], m[14], qx, qy, qz, qw)
        }
    }
}

/**
 * A place in the room AR keeps track of, made by [ArSession.addAnchor]. Where it is in each frame
 * is in [ArFrame.anchors].
 */
public class ArAnchor internal constructor(
    /** Tells this anchor from the others of its AR session. */
    public val id: Long,
) {
    override fun equals(other: Any?): Boolean = other is ArAnchor && other.id == id

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "ArAnchor($id)"
}

/** An anchor as it stood in one frame. */
public class TrackedAnchor internal constructor(
    /** The anchor. */
    public val anchor: ArAnchor,
    /** Where it is in the world, or null while AR has lost it. */
    public val pose: ArPose?,
    /**
     * Where it shows in the frame, in frame coordinates, or null while it's lost or behind the
     * camera. Outside 0 to 1 where it's in front of the camera but off the frame.
     */
    public val framePoint: Offset?,
) {
    override fun toString(): String = "TrackedAnchor(${anchor.id}, $pose, $framePoint)"
}

/** A surface AR found under a point of the frame, from [ArSession.hitTest]. */
public class ArHit internal constructor(
    /**
     * Where the point lies on the surface, facing out of it: its y along the surface's normal,
     * which [ArSession.addAnchor] takes to stand something there.
     */
    public val pose: ArPose,
    /** How far it is from the camera, in metres. */
    public val distanceMetres: Float,
    /** What AR knows of the surface. */
    public val surface: ArSurface,
) {
    override fun toString(): String = "ArHit($surface at $distanceMetres m, $pose)"
}

/** What AR knows of a surface it found. */
public enum class ArSurface {
    /** A flat surface facing up or down, such as a floor, a table or a ceiling. */
    HORIZONTAL_PLANE,

    /** A flat surface standing upright, such as a wall. */
    VERTICAL_PLANE,

    /** A point AR has measured, on a surface it hasn't found the extent of. */
    POINT,
}

/**
 * How far away the scene is across a frame: a grid of distances in metres, each along the
 * camera's view direction (its -z), not along the ray. Coarser than the frame, and smoothed, so
 * an edge is soft rather than exact.
 */
public class ArDepth internal constructor(
    /** When the distances were measured, on the clock [ArFrame.timestampNanos] uses. */
    public val timestampNanos: Long,
    /** Columns in the grid. */
    public val width: Int,
    /** Rows in the grid. */
    public val height: Int,
    /**
     * Where the grid lies in frame coordinates: its first column's left edge to its last
     * column's right, its first row's top to its last row's bottom. It reaches past 0 and 1
     * where the platform measures more than the frame shows.
     */
    public val frameBounds: Rect,
    /** The distances, row by row from the top, 0 where a distance is unknown. */
    private val metres: FloatArray,
) {
    init {
        require(width > 0 && height > 0 && metres.size == width * height) {
            "A depth grid of $width x $height has that many distances"
        }
    }

    /** The distance in metres at [column] and [row] of the grid, or 0 where it's unknown. */
    public operator fun get(column: Int, row: Int): Float {
        require(column in 0 until width && row in 0 until height) {
            "($column, $row) is outside a $width x $height grid"
        }
        return metres[row * width + column]
    }

    /**
     * The distance in metres at [framePoint], in frame coordinates, from the cell under it, or
     * null where it's unknown or outside the grid.
     */
    public fun at(framePoint: Offset): Float? {
        val column = ((framePoint.x - frameBounds.left) / frameBounds.width * width).toInt()
        val row = ((framePoint.y - frameBounds.top) / frameBounds.height * height).toInt()
        if (framePoint.x < frameBounds.left || framePoint.y < frameBounds.top ||
            column !in 0 until width || row !in 0 until height) {
            return null
        }
        return metres[row * width + column].takeIf { it > 0f }
    }

    override fun toString(): String = "ArDepth(at $timestampNanos, $width x $height, $frameBounds)"
}

/** A platform's AR on its open camera, which [OpenedCamera.ar] offers. */
internal fun interface PlatformAr {
    /**
     * Starts AR on the camera, reporting to [listener] until [RunningAr.stop]: the preview the
     * camera shows becomes AR's frames, in the same frame coordinates.
     *
     * @throws IllegalStateException where AR won't start now
     */
    fun start(listener: ArListener): RunningAr
}

/** What a platform's AR reports, from any thread. */
internal interface ArListener {
    /** AR followed another frame. */
    fun onFrame(frame: ArFrame)

    /** AR has ended on its own, as when it lost the camera. Nothing is reported after. */
    fun onStopped()
}

/** A platform's AR while it runs. */
internal interface RunningAr {
    /** As [ArSession.hitTest]. */
    suspend fun hitTest(framePoint: Offset): ArHit?

    /** As [ArSession.addAnchor]. */
    suspend fun addAnchor(pose: ArPose): ArAnchor?

    /** As [ArSession.removeAnchor]. */
    fun removeAnchor(anchor: ArAnchor)

    /** Ends AR and lets go of every anchor; the camera goes back to what it streamed before. */
    fun stop()
}

/** One [CameraSession.runAr], from its start to its end. */
internal class ArRun : ArListener {
    /** What the app is handed, once AR starts. */
    val session = ArSession(this)

    /** Completed with [session] once AR starts, or with why it can't. */
    val started = CompletableDeferred<ArSession>()

    /** Completed once AR has ended, whoever ended it. */
    val stopped = CompletableDeferred<Unit>()

    /** The platform's AR, once started. Written by the session's loop before [started]. */
    @Volatile
    var running: RunningAr? = null

    /** Whether AR has ended, after which nothing reaches the platform. */
    @Volatile
    var ended = false

    /** Told by the session's loop when AR ends on its own, so it can end the run. */
    var onStoppedByPlatform: (() -> Unit)? = null

    override fun onFrame(frame: ArFrame) {
        if (ended) return
        session.mutableFrame.value = frame
        session.mutableTracking.value = frame.tracking
    }

    override fun onStopped() {
        if (!ended) onStoppedByPlatform?.invoke()
    }
}

/**
 * Where a world point shows in the frame, in frame coordinates, for a camera at [cameraPose]
 * (camera-to-world, column-major) with [intrinsics] {fx, fy, cx, cy, skew}, each a fraction of
 * the frame, cy from its top; or null where the point is behind the camera.
 */
internal fun projectToFrame(
    cameraPose: FloatArray,
    intrinsics: FloatArray,
    x: Float,
    y: Float,
    z: Float,
): Offset? {
    // Into the camera's space: the pose's turn is a rotation, so its inverse is its transpose.
    val dx = x - cameraPose[12]
    val dy = y - cameraPose[13]
    val dz = z - cameraPose[14]
    val cx = cameraPose[0] * dx + cameraPose[1] * dy + cameraPose[2] * dz
    val cy = cameraPose[4] * dx + cameraPose[5] * dy + cameraPose[6] * dz
    val cz = cameraPose[8] * dx + cameraPose[9] * dy + cameraPose[10] * dz
    if (cz >= 0f) return null
    val across = cx / -cz
    val up = cy / -cz
    return Offset(
        across * intrinsics[0] + intrinsics[2] - intrinsics[4] * up,
        intrinsics[3] - up * intrinsics[1])
}

/**
 * A depth image as a grid in frame coordinates, in the frame's own order of rows and columns.
 *
 * @param millimetres unsigned, row by row from the image's first row, 0 where unknown
 * @param bufferToTexture where a frame point (u, v) reads the image, as the image's texture
 *  coordinates of (u, 1 - v): 4x4 and column-major, of which only the 2D part counts
 */
internal fun depthInFrame(
    timestampNanos: Long,
    width: Int,
    height: Int,
    millimetres: ShortArray,
    bufferToTexture: FloatArray,
): ArDepth {
    val m = bufferToTexture
    // Texture coordinates of a frame point.
    fun texture(u: Float, v: Float): Pair<Float, Float> {
        val t = 1f - v
        return (m[0] * u + m[4] * t + m[12]) to (m[1] * u + m[5] * t + m[13])
    }
    // The frame's x runs along the image's rows unless the image is held a quarter turn round.
    val turned = abs(m[1]) > abs(m[0])
    val columns = if (turned) height else width
    val rows = if (turned) width else height
    // Where the image's corners land in the frame, by inverting the 2D part.
    val det = m[0] * m[5] - m[4] * m[1]
    val corners = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f).map { (tx, ty) ->
        val ox = tx - m[12]
        val oy = ty - m[13]
        val u = (m[5] * ox - m[4] * oy) / det
        val t = (m[0] * oy - m[1] * ox) / det
        Offset(u, 1f - t)
    }
    val bounds = Rect(
        corners.minOf { it.x }, corners.minOf { it.y }, corners.maxOf { it.x }, corners.maxOf { it.y })
    val metres = FloatArray(columns * rows)
    for (row in 0 until rows) {
        val v = bounds.top + (row + 0.5f) / rows * bounds.height
        for (column in 0 until columns) {
            val u = bounds.left + (column + 0.5f) / columns * bounds.width
            val (tx, ty) = texture(u, v)
            val x = (tx * width).toInt().coerceIn(0, width - 1)
            val y = (ty * height).toInt().coerceIn(0, height - 1)
            metres[row * columns + column] = (millimetres[y * width + x].toInt() and 0xFFFF) / 1000f
        }
    }
    return ArDepth(timestampNanos, columns, rows, bounds, metres)
}
