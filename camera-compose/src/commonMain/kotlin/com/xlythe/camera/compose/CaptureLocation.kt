package com.xlythe.camera.compose

/**
 * Where a picture or video says it was taken, as camera-view's location tagging says on Android:
 * the device's own location by default, nowhere, or a place the app gives. A location is written
 * where the file keeps one: a picture's EXIF GPS tags, and a video's ISO 6709 location.
 */
public sealed interface CaptureLocation {
    /**
     * Where the device is, while the app holds a location permission, and nowhere while it holds
     * none: the library never asks for one. camera-view's default, as
     * `CameraView.setLocationTaggingEnabled(true)`. A platform with no location service the
     * library reads, such as the desktop, tags nothing.
     */
    public data object Device : CaptureLocation

    /**
     * Nowhere: the file says nothing of where it was taken, whatever permission the app holds, as
     * `CameraView.setLocationTaggingEnabled(false)`.
     */
    public data object None : CaptureLocation

    /**
     * [location], whatever permission the app holds: a fix the app has itself, or a place its user
     * picked.
     */
    public class Given(
        /** Where the capture says it was taken. */
        public val location: GeoLocation,
    ) : CaptureLocation {
        override fun equals(other: Any?): Boolean = other is Given && other.location == location

        override fun hashCode(): Int = location.hashCode()

        override fun toString(): String = "Given($location)"
    }
}

/**
 * A place on Earth, in WGS 84, as a location fix gives it: what Android's `Location` holds for a
 * capture's tags, each beyond the coordinates null where it isn't known.
 */
public class GeoLocation(
    /** Degrees north of the equator, from -90 to 90. */
    public val latitude: Double,
    /** Degrees east of the prime meridian, from -180 to 180. */
    public val longitude: Double,
    /** Metres above sea level, below it where negative, or null where unknown. */
    public val altitude: Double? = null,
    /** How far the place may be from the coordinates, in metres, or null where unknown. */
    public val accuracy: Float? = null,
    /** How fast the device was moving, in metres a second, or null where unknown. */
    public val speed: Float? = null,
    /** Which way the device was moving, in degrees clockwise from true north, or null. */
    public val bearing: Float? = null,
    /** When the fix was taken, in milliseconds since 1970 began in UTC, or null where unknown. */
    public val time: Long? = null,
) {
    init {
        require(latitude in -90.0..90.0) { "A latitude is within 90 degrees: $latitude" }
        require(longitude in -180.0..180.0) { "A longitude is within 180 degrees: $longitude" }
        require(altitude == null || altitude.isFinite()) { "An altitude is finite: $altitude" }
        require(accuracy == null || (accuracy.isFinite() && accuracy >= 0f)) {
            "An accuracy is a distance: $accuracy"
        }
        require(speed == null || (speed.isFinite() && speed >= 0f)) { "A speed is a speed: $speed" }
        require(bearing == null || (bearing.isFinite() && bearing >= 0f && bearing < 360f)) {
            "A bearing is from 0 to 360 degrees: $bearing"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is GeoLocation && other.latitude == latitude && other.longitude == longitude &&
            other.altitude == altitude && other.accuracy == accuracy && other.speed == speed &&
            other.bearing == bearing && other.time == time

    override fun hashCode(): Int {
        var hash = latitude.hashCode()
        for (field in listOf(longitude, altitude, accuracy, speed, bearing, time)) {
            hash = 31 * hash + field.hashCode()
        }
        return hash
    }

    override fun toString(): String =
        "GeoLocation($latitude, $longitude, altitude=$altitude, accuracy=$accuracy, " +
            "speed=$speed, bearing=$bearing, time=$time)"
}
