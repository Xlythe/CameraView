package com.xlythe.camera.compose

/**
 * What a picture's file is, as [CameraSession.setPictureFormat] picks it and
 * [CameraCapabilities.pictureFormats] says which the camera writes. In every format, the
 * picture's EXIF orientation says how to turn it upright, and its EXIF says where it was taken
 * where [PictureOptions.location] names a place.
 */
public enum class PictureFormat(
    /** What the file is written as. */
    public val mimeType: MimeType,
) {
    /** JPEG, which every camera writes. */
    JPEG(MimeType.JPEG),

    /**
     * HEIF with HEVC inside: about half a JPEG's size at the same quality. Written by the camera
     * where it can, and otherwise encoded from its JPEG where the device has an HEVC encoder.
     */
    HEIF(MimeType.HEIC),

    /**
     * PNG: lossless, and several times a JPEG's size. A phone's camera writes JPEG, so on a phone
     * it's the camera's JPEG, taken at the highest quality, written again as a PNG; the desktop
     * writes the camera's frame as a PNG directly. Few decoders turn a PNG by its EXIF, so its
     * pixels are stored upright, with an EXIF orientation that says so.
     */
    PNG(MimeType.PNG),

    /**
     * A DNG of the sensor's own readings, before the camera has processed them, which an editor
     * rather than a gallery opens. It's the sensor's whole frame, not cut to what the viewfinder
     * shows, and a look or overlays can't be drawn on it, so they rule it out while they're set.
     * Neither a burst nor a picture beside a recording is taken in it. A webcam sends frames it
     * has already processed, so no webcam has it.
     */
    RAW(MimeType.DNG),

    /**
     * Ultra HDR: a JPEG with a gain map, which an HDR display uses to brighten the highlights and
     * anything else ignores, showing the JPEG beneath. Written by the camera itself, from
     * Android 14, so it's the camera's whole frame as [RAW] is, and a look or overlays rule it
     * out while they're set. Neither a burst nor a picture beside a recording is taken in it.
     */
    ULTRA_HDR(MimeType.JPEG),
}

/** Every format a camera writes: JPEG, where it takes pictures at all. Others not implemented. */
internal val JPEG_ONLY: Map<PictureFormat, Capability<Unit>> =
    PictureFormat.entries.associateWith {
        if (it == PictureFormat.JPEG) Capability.Supported(Unit) else Capability.NotImplemented
    }

/**
 * Whether the format is the camera's whole frame, which nothing is drawn on, as [PictureFormat.RAW]
 * and [PictureFormat.ULTRA_HDR] are.
 */
internal val PictureFormat.isCamerasOwn: Boolean
    get() = this == PictureFormat.RAW || this == PictureFormat.ULTRA_HDR

/**
 * These capabilities with what [format] and drawing rule out: while a look or overlays are
 * [drawn], the formats the camera writes itself and panoramas, which nothing is drawn on; and
 * while [format] is one of those formats, bursts and pictures beside a recording.
 */
internal fun CameraCapabilities.withPictureFormat(
    format: PictureFormat,
    drawn: Boolean,
    motionPhoto: Boolean = false,
): CameraCapabilities {
    var now = this
    if (drawn) {
        now = now.copy(
            pictureFormats = now.pictureFormats.mapValues { (it, capability) ->
                if (it.isCamerasOwn) capability.unavailableFor(UnavailableReason.Combination) else capability
            },
            panorama = now.panorama.unavailableFor(UnavailableReason.Combination),
            motionPhoto = now.motionPhoto.unavailableFor(UnavailableReason.Combination))
    }
    // A motion photo is a JPEG with its clip after it, taken one picture at a time.
    if (format != PictureFormat.JPEG) {
        now = now.copy(motionPhoto = now.motionPhoto.unavailableFor(UnavailableReason.Combination))
    }
    if (motionPhoto) {
        now = now.copy(
            burst = now.burst.unavailableFor(UnavailableReason.Combination),
            exposureBracket = now.exposureBracket.unavailableFor(UnavailableReason.Combination),
            snapshot = now.snapshot.unavailableFor(UnavailableReason.Combination),
            pictureFormats = now.pictureFormats.mapValues { (it, capability) ->
                if (it == PictureFormat.JPEG) capability else capability.unavailableFor(UnavailableReason.Combination)
            })
    }
    if (format.isCamerasOwn) {
        now = now.copy(
            burst = now.burst.unavailableFor(UnavailableReason.Combination),
            snapshot = now.snapshot.unavailableFor(UnavailableReason.Combination))
    }
    return now
}

/**
 * The EXIF orientation [jpeg] says its stored pixels are turned and mirrored by, from 1, upright,
 * to 8, or 1 where it says none.
 */
internal fun exifOrientationOf(jpeg: ByteArray): Int =
    ExifBlock.fromPicture(jpeg)?.let { it.number(it.primary, ExifBlock.TAG_ORIENTATION) }?.toInt()
        ?.takeIf { it in 1..8 } ?: 1

/**
 * [png], a [width] by [height] PNG of [jpeg]'s pixels turned upright, with [jpeg]'s EXIF: the
 * place it was taken and the rest, marked upright at its new size. A PNG is stored upright since
 * few decoders turn one by its EXIF, Android's own among them.
 */
internal fun uprightPngWithExifOf(jpeg: ByteArray, png: ByteArray, width: Int, height: Int): ByteArray =
    ExifBlock.fromPicture(jpeg)?.let { ExifBlock.withExif(png, it.edited(width, height, null)) } ?: png
