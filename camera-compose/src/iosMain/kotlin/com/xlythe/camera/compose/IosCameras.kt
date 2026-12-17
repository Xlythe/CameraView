package com.xlythe.camera.compose

import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusDenied
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVAuthorizationStatusRestricted
import platform.AVFoundation.AVCaptureSessionInterruptionReasonAudioDeviceInUseByAnotherClient
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceInUseByAnotherClient
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableDueToSystemPressure
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground
import platform.AVFoundation.AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableWithMultipleForegroundApps
import platform.AVFoundation.AVErrorApplicationIsNotAuthorizedToUseDevice
import platform.AVFoundation.AVErrorDeviceAlreadyUsedByAnotherSession
import platform.AVFoundation.AVErrorDeviceInUseByAnotherApplication
import platform.AVFoundation.AVErrorDeviceNotConnected
import platform.AVFoundation.AVErrorDeviceWasDisconnected
import platform.AVFoundation.AVErrorUnsupportedDeviceActiveFormat

/** One camera as the shared API lists it, with the AVFoundation device behind it. */
internal class IosCamera(
    /** The camera, as an app sees it. */
    val info: CameraInfo,
    /** The device that opens it: a group of lenses where there's one, else a single lens. */
    val device: CaptureDevice,
    /**
     * The device's zoom factor at its main lens, which the shared scale calls 1: the wide-angle
     * lens of a group, whose zoom factors count from its widest lens.
     */
    val mainZoomFactor: Double,
)

/**
 * The cameras [devices] make, in the order an app most likely wants them: back, front, then
 * plugged in, each in AVFoundation's order.
 *
 * A group of lenses that works as one camera, as an iPhone's back lenses do, is one camera, with
 * its lenses at their zoom ratios, and none of its lenses is listed alone too. Where groups share
 * a lens, the one with the most lenses is listed, as AVFoundation's own camera app uses it. A group
 * whose lenses AVFoundation can't place on its zoom scale is left out, and its lenses are listed
 * alone instead, each at a zoom ratio of 1.
 */
internal fun camerasOf(devices: List<CaptureDevice>): List<IosCamera> {
    val grouped = mutableSetOf<String>()
    val listed = mutableListOf<IosCamera>()
    for (group in devices.filter { it.constituents.isNotEmpty() }
        .sortedByDescending { it.constituents.size }) {
        val ids = group.constituents.map { it.uniqueId }
        if (ids.any { it in grouped }) continue
        val lenses = lensesOf(group) ?: continue
        grouped += ids
        listed += IosCamera(
            CameraInfo(
                id = CameraId(group.uniqueId),
                facing = facingOf(group),
                name = group.name,
                lenses = lenses.ratios.map { CameraLens(it) },
                formats = formatsOf(group),
            ),
            group,
            lenses.mainZoomFactor)
    }
    for (device in devices) {
        if (device.constituents.isNotEmpty() || device.kind in GROUPS ||
            device.kind == DeviceKind.OTHER || device.uniqueId in grouped) {
            continue
        }
        listed += IosCamera(
            CameraInfo(
                id = CameraId(device.uniqueId),
                facing = facingOf(device),
                name = device.name,
                lenses = listOf(CameraLens(1f)),
                formats = formatsOf(device),
            ),
            device,
            mainZoomFactor = 1.0)
    }
    val order = devices.map { it.uniqueId }
    return listed.sortedWith(
        compareBy<IosCamera> { FACING_ORDER.indexOf(it.info.facing) }
            .thenBy { order.indexOf(it.device.uniqueId) })
}

/** Which way a camera points, as the shared API says it. */
private fun facingOf(device: CaptureDevice): CameraFacing = when {
    // Continuity Camera reports the position the phone's lens has, which says nothing about
    // where the phone is pointed.
    device.kind == DeviceKind.EXTERNAL || device.kind == DeviceKind.CONTINUITY ->
        CameraFacing.EXTERNAL
    device.position == DevicePosition.BACK -> CameraFacing.BACK
    device.position == DevicePosition.FRONT -> CameraFacing.FRONT
    else -> CameraFacing.EXTERNAL
}

/** A group's lenses on the shared zoom scale, and its own zoom factor at its main lens. */
private class GroupLenses(
    /** Each lens's zoom ratio, from the widest. */
    val ratios: List<Float>,
    /** The group's zoom factor at its main lens. */
    val mainZoomFactor: Double,
)

/**
 * Where [group]'s lenses sit on the shared zoom scale: each lens's zoom factor, which counts from
 * the widest lens at 1, divided by the main lens's. Null where the group doesn't say enough to
 * place them, or isn't made of lenses this library knows.
 */
private fun lensesOf(group: CaptureDevice): GroupLenses? {
    // Widest first, the order the switch-over factors run in.
    val lenses = group.constituents.sortedBy { LENS_ORDER.indexOf(it.kind) }
    if (lenses.any { it.kind !in LENS_ORDER }) return null
    if (group.switchOverZoomFactors.size != lenses.size - 1) return null
    val factors = listOf(1.0) + group.switchOverZoomFactors
    if (factors.zipWithNext().any { (a, b) -> a >= b }) return null
    val main = factors[lenses.indexOfFirst { it.kind == DeviceKind.WIDE_ANGLE }.coerceAtLeast(0)]
    return GroupLenses(factors.map { (it / main).toFloat() }, main)
}

/**
 * The formats [device] can be opened in: one for each frame size it lists, with every frame rate
 * range it lists at that size, largest first. AVFoundation lists a size several times over, once
 * for each pixel format and binning; which of those opens is [deviceFormatFor]'s.
 */
internal fun formatsOf(device: CaptureDevice): List<CameraFormat> =
    device.formats.groupBy { it.width to it.height }
        .map { (size, formats) ->
            CameraFormat(
                Resolution(size.first, size.second),
                formats.flatMap { it.frameRates }.distinct()
                    .sortedWith(compareBy({ it.start }, { it.endInclusive })))
        }
        .sortedWith(
            compareByDescending<CameraFormat> {
                it.resolution.width.toLong() * it.resolution.height
            }.thenByDescending { it.resolution.width })

/**
 * The AVFoundation format that opens [format] on [device]: of those at its size, the first in
 * full-range 8-bit 4:2:0, the pixel format AVFoundation's own presets choose; else the first in
 * video range; else the first listed. Null where the device has no format of that size.
 */
internal fun deviceFormatFor(device: CaptureDevice, format: CameraFormat): DeviceFormat? {
    val sized = device.formats.filter {
        it.width == format.resolution.width && it.height == format.resolution.height
    }
    return sized.firstOrNull { it.pixelFormat == FULL_RANGE_420 }
        ?: sized.firstOrNull { it.pixelFormat == VIDEO_RANGE_420 }
        ?: sized.firstOrNull()
}

/** The format [device] lists that [active] opens it in. */
internal fun cameraFormatOf(device: CaptureDevice, active: DeviceFormat): CameraFormat =
    formatsOf(device).firstOrNull {
        it.resolution.width == active.width && it.resolution.height == active.height
    } ?: CameraFormat(Resolution(active.width, active.height), active.frameRates)

/**
 * What a camera opened as [configuration] can do: zoom and exposure compensation as far as the
 * device goes, on the shared scale where [mainZoomFactor] is 1, and unsupported where it can't
 * change them at all. [withCapture] adds what it captures.
 */
internal fun capabilitiesOf(
    configuration: Configuration.Done,
    mainZoomFactor: Double,
    formats: List<DeviceFormat> = emptyList(),
): CameraCapabilities {
    val zoom = configuration.zoomFactors
    val bias = configuration.exposureBiases
    // The camera runs at a rate its format takes, and the recorder stamps the frames at it.
    val (steady, slowMotion) = frameRateCapabilities(
        configuration.format.frameRates, formats.flatMap { it.frameRates })
    return CameraCapabilities(
        videoFrameRates = steady,
        slowMotionFrameRates = slowMotion,
        photo = Capability.NotImplemented,
        video = Capability.NotImplemented,
        audio = Capability.NotImplemented,
        zoomRatio = if (zoom.endInclusive > zoom.start) {
            Capability.Supported(
                SupportedRange(
                    (zoom.start / mainZoomFactor).toFloat()..(zoom.endInclusive / mainZoomFactor)
                        .toFloat(),
                    step = 0f))
        } else {
            Capability.Unsupported
        },
        exposureCompensation = if (bias.endInclusive > bias.start) {
            Capability.Supported(SupportedRange(bias, step = 0f))
        } else {
            Capability.Unsupported
        },
    )
}

/**
 * [capabilities] with what [capture] takes: pictures, bursts, exposure brackets and a picture
 * beside a recording where it has a photo pipeline, panoramas, the flash where the camera has one,
 * and recordings, paused as the recorder pauses them, with sound where there's a microphone. Its
 * permission is the session's to weigh.
 */
internal fun withCapture(
    capabilities: CameraCapabilities,
    capture: IosCameraCapture,
): CameraCapabilities {
    val pictures = supportedIf(capture.takesPictures)
    val codecs = capture.codecs
    return capabilities.copy(
        photo = pictures,
        video = Capability.Supported(Unit),
        audio = supportedIf(capture.hasMicrophone),
        snapshot = pictures,
        pause = Capability.Supported(Unit),
        burst = pictures,
        // Stepped through the exposure bias, so over its range.
        exposureBracket = when {
            !capture.takesPictures -> Capability.Unsupported
            capture.exposure == null -> Capability.NotImplemented
            else -> capabilities.exposureCompensation
        },
        // Stitched from the frames for analysis, which every camera streams.
        panorama = Capability.Supported(Unit),
        flash = supportedIf(capture.canFlash),
        pictureFormats = mapOf(
            PictureFormat.JPEG to pictures,
            PictureFormat.HEIF to supportedIf(PhotoCodec.HEIF in codecs),
            // The camera's JPEG, written again by ImageIO.
            PictureFormat.PNG to pictures,
            PictureFormat.RAW to supportedIf(PhotoCodec.RAW in codecs),
            // iOS writes a gain map of its own into HEIF; JPEG_R isn't written here yet.
            PictureFormat.ULTRA_HDR to
                if (capture.takesPictures) Capability.NotImplemented else Capability.Unsupported,
        ),
        photoModes = processedPhotoModes(pictures, pictures),
        // From the camera's Live Photos, which only some presets and formats take: the session
        // moves to the photo preset for them, but never out of a format the app chose.
        motionPhoto = when (capture.motionPhotoSupport) {
            LivePhotoSupport.NOW, LivePhotoSupport.PHOTO_PRESET -> Capability.Supported(Unit)
            LivePhotoSupport.NOT_IN_FORMAT -> Capability.Unavailable(UnavailableReason.Combination)
            LivePhotoSupport.NEVER -> Capability.Unsupported
        },
    )
}

/**
 * [capabilities] with AR as [world] runs it: on a back camera where the device tracks the world,
 * measuring depth where it has a LiDAR scanner; unsupported on a camera that doesn't face away
 * from the user, and in the simulator, which has no world tracking.
 */
internal fun CameraCapabilities.withArOf(facing: CameraFacing, world: WorldTracking): CameraCapabilities {
    if (facing != CameraFacing.BACK || !world.isSupported) {
        return copy(ar = Capability.Unsupported, arDepth = Capability.Unsupported)
    }
    return copy(ar = Capability.Supported(Unit), arDepth = supportedIf(world.isDepthSupported))
}

/** Supported where [supported], and otherwise unsupported. */
private fun supportedIf(supported: Boolean): Capability<Unit> =
    if (supported) Capability.Supported(Unit) else Capability.Unsupported

/**
 * The shared permission state for AVFoundation's authorization status [status]: not determined
 * means the system will prompt, so asking can help. A status this library doesn't know reads as
 * denied, so nothing opens on a guess.
 */
internal fun permissionStatusOf(status: Long): PermissionStatus = when (status) {
    AVAuthorizationStatusAuthorized -> PermissionStatus.GRANTED
    AVAuthorizationStatusNotDetermined -> PermissionStatus.REQUESTABLE
    AVAuthorizationStatusRestricted -> PermissionStatus.RESTRICTED
    AVAuthorizationStatusDenied -> PermissionStatus.DENIED
    else -> PermissionStatus.DENIED
}

/**
 * Why the system stopped a session, for AVFoundation's interruption reason [reason]. Sensitive
 * content mitigation, which iOS 26 adds, a reason from a later iOS, and no reason at all are
 * [InterruptionReason.OTHER]: the system has the camera, and gives it back.
 */
internal fun interruptionReasonOf(reason: Long?): InterruptionReason = when (reason) {
    AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableInBackground ->
        InterruptionReason.BACKGROUND
    AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableWithMultipleForegroundApps ->
        InterruptionReason.MULTITASKING
    AVCaptureSessionInterruptionReasonVideoDeviceNotAvailableDueToSystemPressure ->
        InterruptionReason.SYSTEM_PRESSURE
    AVCaptureSessionInterruptionReasonVideoDeviceInUseByAnotherClient,
    AVCaptureSessionInterruptionReasonAudioDeviceInUseByAnotherClient ->
        InterruptionReason.IN_USE_BY_ANOTHER_APP
    else -> InterruptionReason.OTHER
}

/**
 * The shared failure for AVFoundation's error [code], with the camera permission as it stands
 * from [cameraPermission] for an app the system won't let use the camera.
 */
internal fun failureOf(code: Long, cameraPermission: () -> PermissionStatus): CameraFailure =
    when (code) {
        AVErrorApplicationIsNotAuthorizedToUseDevice -> CameraFailure.PermissionDenied(
            cameraPermission().takeIf { it != PermissionStatus.GRANTED }
                ?: PermissionStatus.DENIED)
        AVErrorDeviceInUseByAnotherApplication, AVErrorDeviceAlreadyUsedByAnotherSession ->
            CameraFailure.InUse
        AVErrorDeviceWasDisconnected, AVErrorDeviceNotConnected -> CameraFailure.Disconnected
        AVErrorUnsupportedDeviceActiveFormat -> CameraFailure.UnsupportedFormat
        else -> CameraFailure.SystemError(code.toInt())
    }

/** The device types that are groups of lenses. */
private val GROUPS = setOf(DeviceKind.DUAL, DeviceKind.DUAL_WIDE, DeviceKind.TRIPLE)

/** The built-in lenses, widest first. */
private val LENS_ORDER = listOf(DeviceKind.ULTRA_WIDE, DeviceKind.WIDE_ANGLE, DeviceKind.TELEPHOTO)

/** The order cameras are listed in by facing. */
private val FACING_ORDER = listOf(CameraFacing.BACK, CameraFacing.FRONT, CameraFacing.EXTERNAL)

/** Core Video's kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, '420f'. */
internal const val FULL_RANGE_420: Long = 0x34323066

/** Core Video's kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, '420v'. */
internal const val VIDEO_RANGE_420: Long = 0x34323076
