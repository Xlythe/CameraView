package com.xlythe.camera.compose

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a [MotionSample] measures. */
public enum class MotionType {
    /**
     * The gyroscope: how fast the device turns about each axis, in radians a second,
     * counterclockwise as seen looking back along the axis toward its origin.
     */
    ROTATION_RATE,

    /**
     * The accelerometer: metres a second squared along each axis, gravity included, so a device
     * at rest reads about 9.8 along whichever axis points up.
     */
    ACCELERATION,
}

/**
 * One reading of the device's motion, handed to an analyzer with the frame it came before, in
 * that frame's axes: x along its rows, y down its columns and z out of the lens toward the
 * scene, as the frame's buffer lies before its [CameraFrame.rotationDegrees].
 */
public class MotionSample internal constructor(
    /** What the reading measures. */
    public val type: MotionType,
    /** When the sensor read it, in nanoseconds on the clock that stamps the frames. */
    public val timestampNanos: Long,
    /** The reading along the frame's x axis. */
    public val x: Float,
    /** The reading along the frame's y axis. */
    public val y: Float,
    /** The reading along the frame's z axis. */
    public val z: Float,
) {
    override fun equals(other: Any?): Boolean =
        other is MotionSample && other.type == type && other.timestampNanos == timestampNanos &&
            other.x == x && other.y == y && other.z == z

    override fun hashCode(): Int {
        var hash = type.hashCode() * 31 + timestampNanos.hashCode()
        for (value in floatArrayOf(x, y, z)) hash = hash * 31 + value.hashCode()
        return hash
    }

    override fun toString(): String = "MotionSample($type at $timestampNanos: $x, $y, $z)"

    /**
     * This reading in the axes of a frame whose pixels a platform turned clockwise by [turn],
     * then mirrored left to right where [mirrored] says, from the sensor's. A turn moves both
     * kinds alike; a mirror flips an acceleration's x, and a rotation's y and z, as a rotation
     * seen in a mirror turns the other way.
     */
    internal fun inFrame(turn: Int, mirrored: Boolean): MotionSample {
        var nx = x
        var ny = y
        repeat(((turn / 90) % 4 + 4) % 4) {
            val turnedX = -ny
            ny = nx
            nx = turnedX
        }
        var nz = z
        if (mirrored) {
            if (type == MotionType.ACCELERATION) {
                nx = -nx
            } else {
                ny = -ny
                nz = -nz
            }
        }
        if (nx == x && ny == y && nz == z) return this
        return MotionSample(type, timestampNanos, nx, ny, nz)
    }
}

/**
 * The camera's axes in the device's: each of its x (along the sensor's rows), y (down its
 * columns) and z (out of the lens toward the scene) as a vector of the device's x (right in its
 * natural orientation), y (up) and z (out of the screen), for a camera whose picture turns
 * clockwise by [sensorTurn] to stand upright, unmirrored, facing the user where [front] says.
 * camera-view's motion recorder lays a camera's axes out the same way.
 */
internal fun cameraAxes(sensorTurn: Int, front: Boolean): Array<IntArray> {
    // Upright, the back camera's x is the device's, its y down the screen and its z away from
    // the user; the front camera looks the other way, so its x and z turn round.
    var x = if (front) intArrayOf(-1, 0, 0) else intArrayOf(1, 0, 0)
    var y = intArrayOf(0, -1, 0)
    val z = if (front) intArrayOf(0, 0, 1) else intArrayOf(0, 0, -1)
    repeat(((sensorTurn / 90) % 4 + 4) % 4) {
        val nextX = y
        y = intArrayOf(-x[0], -x[1], -x[2])
        x = nextX
    }
    return arrayOf(x, y, z)
}

/**
 * A reading in the device's axes, [x], [y] and [z], as a sample in the camera's [axes] from
 * [cameraAxes].
 */
internal fun motionSampleOf(
    type: MotionType,
    timestampNanos: Long,
    x: Float,
    y: Float,
    z: Float,
    axes: Array<IntArray>,
): MotionSample {
    fun along(axis: IntArray) = axis[0] * x + axis[1] * y + axis[2] * z
    return MotionSample(type, timestampNanos, along(axes[0]), along(axes[1]), along(axes[2]))
}

/**
 * The readings a platform's sensors hand over while frames are analyzed, kept until a frame
 * after them takes them: at most [capacity], dropping the oldest, so an analyzer that stalls
 * costs no more than a couple of seconds of readings. Readings come on the sensors' thread and
 * go on the analyzer's.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class MotionBuffer(
    /** The most readings kept. */
    private val capacity: Int = CAPACITY,
) {
    /** Held while the ring changes: readings come about every 2 ms, so a spin is short. */
    private val lock = AtomicInt(0)

    /** The kept readings, oldest first from [start]. Guarded by [lock]. */
    private val ring = arrayOfNulls<MotionSample>(capacity)

    /** Where the oldest kept reading is. Guarded by [lock]. */
    private var start = 0

    /** How many readings are kept. Guarded by [lock]. */
    private var count = 0

    /** Keeps [sample], dropping the oldest where it's full. */
    fun add(sample: MotionSample) = locked {
        ring[(start + count) % capacity] = sample
        if (count < capacity) count++ else start = (start + 1) % capacity
    }

    /**
     * The readings up to [untilNanos], in the order they came, which no later call sees again;
     * readings after it stay for the next frame.
     */
    fun takeUntil(untilNanos: Long): List<MotionSample> = locked {
        if (count == 0) return@locked emptyList()
        val taken = ArrayList<MotionSample>()
        while (count > 0) {
            val sample = ring[start]!!
            if (sample.timestampNanos > untilNanos) break
            taken += sample
            ring[start] = null
            start = (start + 1) % capacity
            count--
        }
        taken
    }

    private inline fun <T> locked(block: () -> T): T {
        while (!lock.compareAndSet(0, 1)) {
            // Another thread is moving a reading in or out.
        }
        try {
            return block()
        } finally {
            lock.store(0)
        }
    }

    internal companion object {
        /** Two seconds of a gyroscope and an accelerometer each read 250 times a second. */
        const val CAPACITY = 1000
    }
}
