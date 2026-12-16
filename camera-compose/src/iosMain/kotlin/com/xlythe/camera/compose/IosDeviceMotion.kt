package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreMotion.CMMotionManager
import platform.Foundation.NSOperationQueue

/** The device's gyroscope and accelerometer, for analyzers that asked for the motion. */
internal interface DeviceMotion {
    /**
     * Hands [onReading] each reading from a thread of its own until the result is closed, in the
     * device's axes as Android's sensors read them: x right in portrait, y up, z out of the
     * screen; rotation counterclockwise in radians a second, acceleration in metres a second
     * squared with gravity read upward. Null where the device has no motion sensors.
     */
    fun start(onReading: (MotionType, Long, Float, Float, Float) -> Unit): AutoCloseable?
}

/**
 * Core Motion's device motion, read 100 times a second: bias-corrected rotation, and gravity
 * with the user's acceleration. Its timestamps count from boot on the host clock, as the
 * camera's frames do.
 */
@OptIn(ExperimentalForeignApi::class)
internal object CoreMotionDeviceMotion : DeviceMotion {
    /** Standard gravity, as Core Motion's unit of acceleration, in metres a second squared. */
    private const val GRAVITY = 9.80665f

    /** How often the motion is read, in seconds. */
    private const val INTERVAL_SECONDS = 0.01

    override fun start(
        onReading: (MotionType, Long, Float, Float, Float) -> Unit,
    ): AutoCloseable? {
        val manager = CMMotionManager()
        if (!manager.deviceMotionAvailable) return null
        manager.deviceMotionUpdateInterval = INTERVAL_SECONDS
        manager.startDeviceMotionUpdatesToQueue(NSOperationQueue()) { motion, _ ->
            motion ?: return@startDeviceMotionUpdatesToQueue
            val nanos = (motion.timestamp * 1e9).toLong()
            motion.rotationRate.useContents {
                onReading(MotionType.ROTATION_RATE, nanos, x.toFloat(), y.toFloat(), z.toFloat())
            }
            // Core Motion reads gravity downward, in g; Android's accelerometer, upward.
            val (gx, gy, gz) = motion.gravity.useContents { Triple(x, y, z) }
            motion.userAcceleration.useContents {
                onReading(MotionType.ACCELERATION, nanos, -(gx + x).toFloat() * GRAVITY,
                    -(gy + y).toFloat() * GRAVITY, -(gz + z).toFloat() * GRAVITY)
            }
        }
        return AutoCloseable { manager.stopDeviceMotionUpdates() }
    }
}
