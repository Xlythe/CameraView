package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.Foundation.NSDate
import platform.Foundation.NSLock
import platform.Foundation.timeIntervalSince1970
import platform.darwin.NSObject

/** Where the device is, for the captures tagged with [CaptureLocation.Device]. */
internal interface DeviceLocation : AutoCloseable {
    /** The device's latest fix, or null without a recent one or without the app's permission. */
    fun current(): GeoLocation?
}

/** No location at all, where a camera has no way to know one. */
internal object NoDeviceLocation : DeviceLocation {
    override fun current(): GeoLocation? = null

    override fun close() {}
}

/**
 * Where Core Location says the device is, while the camera is open, as camera-view's location
 * tracker follows Android's: it follows the device only while the app holds a location
 * permission, and never asks for one. Created where [main] runs Core Location's callbacks, and
 * closed with the camera.
 *
 * iOS 13 says whether the app may use the location only through a call iOS 14 deprecated, so
 * there it follows nothing.
 */
@OptIn(ExperimentalForeignApi::class)
internal class CoreLocationSource(
    /** The main thread, where the location manager lives and tells of each fix. */
    private val main: SerialQueue = mainQueue,
) : DeviceLocation {
    /** Guards [latest], which the main thread writes and captures read. */
    private val lock = NSLock()

    /** The newest fix Core Location gave, or null before one. */
    private var latest: GeoLocation? = null

    /**
     * The location manager, made on the main thread and used only there, while it follows the
     * device.
     */
    private var manager: CLLocationManager? = null

    /** Hears each fix, and keeps it. The manager holds its delegate weakly, so this holds it. */
    private val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
        override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
            (didUpdateLocations.lastOrNull() as? CLLocation)?.let(::keep)
        }
    }

    init {
        main.async {
            if (!atLeastIos(14)) return@async
            val manager = CLLocationManager()
            val status = manager.authorizationStatus
            if (status != kCLAuthorizationStatusAuthorizedWhenInUse &&
                status != kCLAuthorizationStatusAuthorizedAlways
            ) {
                return@async
            }
            manager.delegate = delegate
            manager.location?.let(::keep)
            manager.startUpdatingLocation()
            this.manager = manager
        }
    }

    override fun current(): GeoLocation? {
        lock.lock()
        val fix = latest
        lock.unlock()
        return fix?.takeIf { (it.time ?: 0) >= nowMillis() - STALE_MILLIS }
    }

    override fun close() {
        // After the main thread made the manager, if it did: the queue runs in order.
        main.async {
            manager?.stopUpdatingLocation()
            manager?.delegate = null
            manager = null
        }
    }

    /** Keeps [fix] as the latest, where it's a position at all. */
    private fun keep(fix: CLLocation) {
        val location = geoLocationOf(fix) ?: return
        lock.lock()
        latest = location
        lock.unlock()
    }

    private companion object {
        /** How old a fix may be and still say where the device is: camera-view's two hours. */
        const val STALE_MILLIS = 2 * 60 * 60 * 1000L

        /** Now, in milliseconds since 1970 began in UTC. */
        fun nowMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
    }
}

/**
 * [fix] as the shared location, or null where it holds no position. Core Location marks each
 * reading it doesn't know with a negative accuracy or value, and its altitude is above sea level.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun geoLocationOf(fix: CLLocation): GeoLocation? {
    if (fix.horizontalAccuracy < 0) return null
    val (latitude, longitude) = fix.coordinate.useContents { latitude to longitude }
    return runCatching {
        GeoLocation(
            latitude = latitude,
            longitude = longitude,
            altitude = fix.altitude.takeIf { fix.verticalAccuracy >= 0 },
            accuracy = fix.horizontalAccuracy.toFloat(),
            speed = fix.speed.takeIf { it >= 0 }?.toFloat(),
            bearing = fix.course.takeIf { it >= 0 && it < 360 }?.toFloat(),
            time = (fix.timestamp.timeIntervalSince1970 * 1000).toLong(),
        )
    }.getOrNull()
}
