@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageCreateWithImageInRect
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGImageRetain
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.CoreGraphics.kCGInterpolationHigh
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSMutableData
import platform.Foundation.NSNumber
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationAddImageFromSource
import platform.ImageIO.CGImageDestinationCreateWithData
import platform.ImageIO.CGImageDestinationFinalize
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.CGImageSourceGetType
import platform.ImageIO.CGImageSourceRef
import platform.ImageIO.kCGImageDestinationLossyCompressionQuality
import platform.ImageIO.kCGImagePropertyExifDateTimeOriginal
import platform.ImageIO.kCGImagePropertyExifDictionary
import platform.ImageIO.kCGImagePropertyExifPixelXDimension
import platform.ImageIO.kCGImagePropertyExifPixelYDimension
import platform.ImageIO.kCGImagePropertyGPSAltitude
import platform.ImageIO.kCGImagePropertyGPSAltitudeRef
import platform.ImageIO.kCGImagePropertyGPSDateStamp
import platform.ImageIO.kCGImagePropertyGPSDictionary
import platform.ImageIO.kCGImagePropertyGPSHPositioningError
import platform.ImageIO.kCGImagePropertyGPSLatitude
import platform.ImageIO.kCGImagePropertyGPSLatitudeRef
import platform.ImageIO.kCGImagePropertyGPSLongitude
import platform.ImageIO.kCGImagePropertyGPSLongitudeRef
import platform.ImageIO.kCGImagePropertyGPSSpeed
import platform.ImageIO.kCGImagePropertyGPSSpeedRef
import platform.ImageIO.kCGImagePropertyGPSTimeStamp
import platform.ImageIO.kCGImagePropertyGPSTrack
import platform.ImageIO.kCGImagePropertyGPSTrackRef
import platform.ImageIO.kCGImagePropertyOrientation
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the app adds to a picture's or video's metadata beyond the camera's own. */
internal class CaptureMetadata(
    /** Where it was taken, or null to say nothing of it. */
    val location: GeoLocation? = null,
)

/**
 * The metadata of a picture whose camera wrote [camera], ImageIO's property dictionary, with what
 * [metadata] adds: its location as EXIF's GPS fields. Everything the camera wrote stays, the
 * orientation it tagged included.
 */
internal fun photoMetadata(camera: Map<Any?, Any?>, metadata: CaptureMetadata): Map<Any?, Any?> {
    val properties = camera.toMutableMap()
    metadata.location?.let { properties[PhotoKeys.gps] = gpsProperties(it) }
    return properties
}

/** [location] as ImageIO's GPS dictionary, which it writes as EXIF's GPS IFD. */
internal fun gpsProperties(location: GeoLocation): Map<Any?, Any?> {
    val gps = mutableMapOf<Any?, Any?>(
        PhotoKeys.latitude to NSNumber(double = abs(location.latitude)),
        PhotoKeys.latitudeRef to if (location.latitude < 0) "S" else "N",
        PhotoKeys.longitude to NSNumber(double = abs(location.longitude)),
        PhotoKeys.longitudeRef to if (location.longitude < 0) "W" else "E",
    )
    location.time?.let {
        gps[PhotoKeys.timeStamp] = utcTime(it)
        gps[PhotoKeys.dateStamp] = utcDate(it)
    }
    location.altitude?.let {
        gps[PhotoKeys.altitude] = NSNumber(double = abs(it))
        // 0 above sea level, 1 below.
        gps[PhotoKeys.altitudeRef] = NSNumber(int = if (it < 0) 1 else 0)
    }
    location.accuracy?.let { gps[PhotoKeys.positioningError] = NSNumber(double = it.toDouble()) }
    location.speed?.let {
        // EXIF's speed is in kilometres an hour for the reference K.
        gps[PhotoKeys.speed] = NSNumber(double = it.toDouble() * 3.6)
        gps[PhotoKeys.speedRef] = "K"
    }
    location.bearing?.let {
        gps[PhotoKeys.track] = NSNumber(double = it.toDouble())
        // Measured from true north.
        gps[PhotoKeys.trackRef] = "T"
    }
    return gps
}

/**
 * [file], a picture's file, written again with [metadata] as its properties, through ImageIO,
 * which encodes the picture again in the file's own format. Null where ImageIO can't read or
 * write it.
 */
internal fun withMetadata(file: NSData, metadata: Map<Any?, Any?>): NSData? {
    val data = CFBridgingRetain(file) ?: return null
    val properties = CFBridgingRetain(metadata)
    val out = NSMutableData()
    val outRef = CFBridgingRetain(out)
    try {
        val source = CGImageSourceCreateWithData(data.reinterpret(), null) ?: return null
        try {
            val type = CGImageSourceGetType(source) ?: return null
            val destination = CGImageDestinationCreateWithData(outRef?.reinterpret(), type, 1u, null)
                ?: return null
            try {
                CGImageDestinationAddImageFromSource(destination, source, 0u, properties?.reinterpret())
                return if (CGImageDestinationFinalize(destination)) out else null
            } finally {
                CFRelease(destination)
            }
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(data)
        properties?.let { CFRelease(it) }
        outRef?.let { CFRelease(it) }
    }
}

/**
 * [file], a picture's file, cut to [frame], a region in frame coordinates of the picture as
 * stored, before its orientation turns it: decoded, cut and encoded again in its own format by
 * ImageIO, with its metadata, its orientation included. [file] itself where [frame] is the whole
 * picture, and null where ImageIO can't read or write it.
 */
internal fun croppedPicture(file: NSData, frame: Rect): NSData? = reshapedPicture(file, frame, null)

/**
 * [file], a picture's file, cut to [frame] where there's one, as [croppedPicture] cuts it, then
 * shrunk until its shorter side is [lines] pixels where it's longer, then drawn on by [effects]
 * where there are some, as it's seen once [orientation] turns it: encoded again in its own format
 * with its metadata. [file] itself where none of them changes it, and null where ImageIO or Core
 * Image can't read or write it.
 */
internal fun reshapedPicture(
    file: NSData,
    frame: Rect?,
    lines: Int?,
    effects: CoreImageEffects? = null,
    orientation: MediaOrientation = MediaOrientation.NORMAL,
): NSData? {
    val data = CFBridgingRetain(file) ?: return null
    val out = NSMutableData()
    val outRef = CFBridgingRetain(out)
    try {
        val source = CGImageSourceCreateWithData(data.reinterpret(), null) ?: return null
        try {
            val image = CGImageSourceCreateImageAtIndex(source, 0u, null) ?: return null
            try {
                val width = CGImageGetWidth(image).toInt()
                val height = CGImageGetHeight(image).toInt()
                val rect = frame?.let { pixelRect(it, width, height, even = false) }
                    ?: PixelRect(0, 0, width, height)
                val shorter = minOf(rect.width, rect.height)
                val scale = if (lines != null && shorter > lines) lines.toDouble() / shorter else 1.0
                if (rect.width == width && rect.height == height && scale == 1.0 && effects == null) {
                    return file
                }
                val cut = if (rect.width == width && rect.height == height) {
                    CGImageRetain(image)
                } else {
                    CGImageCreateWithImageInRect(
                        image,
                        CGRectMake(
                            rect.x.toDouble(), rect.y.toDouble(),
                            rect.width.toDouble(), rect.height.toDouble()),
                    )
                } ?: return null
                val sized = if (scale == 1.0) {
                    cut
                } else {
                    try {
                        scaled(
                            cut,
                            maxOf(1, (rect.width * scale).roundToInt()),
                            maxOf(1, (rect.height * scale).roundToInt()),
                        ) ?: return null
                    } finally {
                        CGImageRelease(cut)
                    }
                }
                val shaped = if (effects == null) {
                    sized
                } else {
                    try {
                        effects.drawnImage(sized, orientation.rotationDegrees, orientation.isMirrored) ?: return null
                    } finally {
                        CGImageRelease(sized)
                    }
                }
                try {
                    val type = CGImageSourceGetType(source) ?: return null
                    val destination =
                        CGImageDestinationCreateWithData(outRef?.reinterpret(), type, 1u, null)
                            ?: return null
                    val size = PixelRect(
                        0, 0, CGImageGetWidth(shaped).toInt(), CGImageGetHeight(shaped).toInt())
                    val properties = CFBridgingRetain(croppedProperties(source, size))
                    try {
                        CGImageDestinationAddImage(destination, shaped, properties?.reinterpret())
                        return if (CGImageDestinationFinalize(destination)) out else null
                    } finally {
                        properties?.let { CFRelease(it) }
                        CFRelease(destination)
                    }
                } finally {
                    CGImageRelease(shaped)
                }
            } finally {
                CGImageRelease(image)
            }
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(data)
        outRef?.let { CFRelease(it) }
    }
}

/** [image] drawn at [width] x [height], which the caller releases; null where it can't be. */
private fun scaled(image: CGImageRef, width: Int, height: Int): CGImageRef? {
    val space = CGColorSpaceCreateDeviceRGB()
    try {
        val context = CGBitmapContextCreate(
            null, width.convert(), height.convert(), 8u, (width * 4).convert(), space,
            CGImageAlphaInfo.kCGImageAlphaPremultipliedFirst.value or kCGBitmapByteOrder32Little,
        ) ?: return null
        try {
            CGContextSetInterpolationQuality(context, kCGInterpolationHigh)
            CGContextDrawImage(
                context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
            return CGBitmapContextCreateImage(context)
        } finally {
            CGContextRelease(context)
        }
    } finally {
        CGColorSpaceRelease(space)
    }
}

/**
 * The properties of [source]'s picture for a copy of it cut to [rect]: all of them, with EXIF's
 * pixel size made the cut's, and at the quality the camera writes.
 */
private fun croppedProperties(source: CGImageSourceRef, rect: PixelRect): Map<Any?, Any?> {
    val read = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null))
    val properties = (read as? Map<*, *>)
        ?.entries?.associate { (key, value) -> key to value }?.toMutableMap() ?: mutableMapOf()
    (properties[PhotoKeys.exif] as? Map<*, *>)?.let { exif ->
        properties[PhotoKeys.exif] = exif.entries.associate { (key, value) -> key to value } + mapOf(
            PhotoKeys.exifWidth to NSNumber(int = rect.width),
            PhotoKeys.exifHeight to NSNumber(int = rect.height),
        )
    }
    properties[PhotoKeys.quality] = NSNumber(double = CROP_QUALITY)
    return properties
}

/** The quality a cut picture is encoded again at, near what the camera writes. */
private const val CROP_QUALITY = 0.95

/**
 * How to turn a picture with [metadata] upright: its EXIF orientation, which AVFoundation tags
 * as its connection turns and mirrors the camera's frames. Upright where it has none.
 */
internal fun orientationOf(metadata: Map<Any?, Any?>): MediaOrientation {
    val value = when (val tag = metadata[PhotoKeys.orientation]) {
        is NSNumber -> tag.intValue
        is Number -> tag.toInt()
        else -> 1
    }
    return MediaOrientation.entries.getOrNull(value - 1) ?: MediaOrientation.NORMAL
}

/** [millis] since 1970 as EXIF's GPS time of day in UTC: hours, minutes and seconds. */
internal fun utcTime(millis: Long): String {
    val ofDay = millis.mod(MILLIS_PER_DAY)
    val hours = ofDay / 3_600_000
    val minutes = ofDay / 60_000 % 60
    val seconds = ofDay / 1000 % 60
    val hundredths = ofDay % 1000 / 10
    return "${two(hours)}:${two(minutes)}:${two(seconds)}.${two(hundredths)}"
}

/** [millis] since 1970 as EXIF's GPS date in UTC: year, month and day, colon separated. */
internal fun utcDate(millis: Long): String {
    // Howard Hinnant's days-to-civil, which holds for every date in the proleptic Gregorian
    // calendar.
    val days = millis.floorDiv(MILLIS_PER_DAY) + 719_468
    val era = days.floorDiv(146_097L)
    val dayOfEra = days - era * 146_097
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val monthIndex = (5 * dayOfYear + 2) / 153
    val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
    val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
    val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
    return "${year.toString().padStart(4, '0')}:${two(month)}:${two(day)}"
}

/** [value] in two digits. */
private fun two(value: Long): String = value.toString().padStart(2, '0')

/** Milliseconds in a day. */
private const val MILLIS_PER_DAY = 86_400_000L

/** ImageIO's property keys, as the strings its dictionaries hold. */
internal object PhotoKeys {
    /** The EXIF orientation, 1 to 8. */
    val orientation = key(kCGImagePropertyOrientation)

    /** The GPS dictionary. */
    val gps = key(kCGImagePropertyGPSDictionary)

    /** The EXIF dictionary. */
    val exif = key(kCGImagePropertyExifDictionary)

    /** When the picture was taken, local time, as EXIF writes it. */
    val dateTimeOriginal = key(kCGImagePropertyExifDateTimeOriginal)

    /** EXIF's record of the picture's width. */
    val exifWidth = key(kCGImagePropertyExifPixelXDimension)

    /** EXIF's record of the picture's height. */
    val exifHeight = key(kCGImagePropertyExifPixelYDimension)

    /** The quality a lossy encoder writes at, from 0 to 1. */
    val quality = key(kCGImageDestinationLossyCompressionQuality)

    /** Latitude, in degrees, unsigned. */
    val latitude = key(kCGImagePropertyGPSLatitude)

    /** N or S. */
    val latitudeRef = key(kCGImagePropertyGPSLatitudeRef)

    /** Longitude, in degrees, unsigned. */
    val longitude = key(kCGImagePropertyGPSLongitude)

    /** E or W. */
    val longitudeRef = key(kCGImagePropertyGPSLongitudeRef)

    /** Altitude, in metres, unsigned. */
    val altitude = key(kCGImagePropertyGPSAltitude)

    /** 0 above sea level, 1 below. */
    val altitudeRef = key(kCGImagePropertyGPSAltitudeRef)

    /** The UTC time of day of the fix. */
    val timeStamp = key(kCGImagePropertyGPSTimeStamp)

    /** The UTC date of the fix. */
    val dateStamp = key(kCGImagePropertyGPSDateStamp)

    /** How far off the position may be, in metres. */
    val positioningError = key(kCGImagePropertyGPSHPositioningError)

    /** Speed over the ground. */
    val speed = key(kCGImagePropertyGPSSpeed)

    /** The unit of [speed]: K for kilometres an hour. */
    val speedRef = key(kCGImagePropertyGPSSpeedRef)

    /** Direction of movement, in degrees. */
    val track = key(kCGImagePropertyGPSTrack)

    /** What [track] is measured from: T for true north. */
    val trackRef = key(kCGImagePropertyGPSTrackRef)

    /** [ref], a constant of ImageIO's, as the string it is. */
    private fun key(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String
}

/** A PNG ImageIO wrote, and its size. */
internal class UprightPng(
    /** The file's bytes, with no metadata. */
    val bytes: NSData,
    /** Its width, in pixels. */
    val width: Int,
    /** Its height, in pixels. */
    val height: Int,
)

/**
 * The picture in [file], turned and mirrored upright as its EXIF orientation says, at its full
 * size, written again as a PNG with no metadata, which the caller adds; null where ImageIO can't
 * read or write it. The picture's colour profile goes with its pixels.
 */
internal fun uprightPngOf(file: NSData): UprightPng? {
    val data = CFBridgingRetain(file) ?: return null
    val out = NSMutableData()
    val outRef = CFBridgingRetain(out)
    val type = CFBridgingRetain("public.png")
    try {
        val source = CGImageSourceCreateWithData(data.reinterpret(), null) ?: return null
        try {
            val stored = (CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null)) as? Map<*, *>)
                ?: return null
            val side = maxOf(
                (stored["PixelWidth"] as? NSNumber)?.intValue ?: return null,
                (stored["PixelHeight"] as? NSNumber)?.intValue ?: return null)
            // A "thumbnail" of the whole picture, turned by its orientation, is the upright picture.
            val options = CFBridgingRetain(
                mapOf<Any?, Any?>(
                    "kCGImageSourceCreateThumbnailFromImageAlways" to NSNumber(bool = true),
                    "kCGImageSourceCreateThumbnailWithTransform" to NSNumber(bool = true),
                    "kCGImageSourceThumbnailMaxPixelSize" to NSNumber(int = side),
                ))
            val image = try {
                CGImageSourceCreateThumbnailAtIndex(source, 0u, options?.reinterpret()) ?: return null
            } finally {
                options?.let { CFRelease(it) }
            }
            try {
                val destination =
                    CGImageDestinationCreateWithData(outRef?.reinterpret(), type?.reinterpret(), 1u, null)
                        ?: return null
                try {
                    CGImageDestinationAddImage(destination, image, null)
                    if (!CGImageDestinationFinalize(destination)) return null
                    return UprightPng(out, CGImageGetWidth(image).toInt(), CGImageGetHeight(image).toInt())
                } finally {
                    CFRelease(destination)
                }
            } finally {
                CGImageRelease(image)
            }
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(data)
        outRef?.let { CFRelease(it) }
        type?.let { CFRelease(it) }
    }
}
