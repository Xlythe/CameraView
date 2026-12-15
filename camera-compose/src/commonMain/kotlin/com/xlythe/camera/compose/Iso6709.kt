package com.xlythe.camera.compose

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * [location] as ISO 6709's string, as Photos and players read a video's location: signed
 * latitude and longitude in degrees, the altitude in metres where it's known, and a slash.
 */
internal fun iso6709(location: GeoLocation): String = buildString {
    append(signed(location.latitude, 2, 4))
    append(signed(location.longitude, 3, 4))
    location.altitude?.let { append(signed(it, 3, 3)) }
    append('/')
}

/** [value] with its sign, [whole] digits at least before the point and [decimals] after. */
private fun signed(value: Double, whole: Int, decimals: Int): String {
    var scale = 1L
    repeat(decimals) { scale *= 10 }
    val scaled = (abs(value) * scale).roundToLong()
    val integer = (scaled / scale).toString().padStart(whole, '0')
    val fraction = (scaled % scale).toString().padStart(decimals, '0')
    return (if (value < 0) "-" else "+") + integer + "." + fraction
}
