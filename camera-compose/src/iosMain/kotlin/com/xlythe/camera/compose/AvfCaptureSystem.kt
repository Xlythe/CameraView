@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValue
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureMultiCamSession
import platform.AVFoundation.isMultiCamSupported
import platform.AVFoundation.AVCaptureDeviceDiscoverySession
import platform.AVFoundation.AVCaptureDeviceFormat
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureDevicePositionBack
import platform.AVFoundation.AVCaptureDevicePositionFront
import platform.AVFoundation.AVCaptureDevicePositionUnspecified
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInDualCamera
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInDualWideCamera
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInTelephotoCamera
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInTripleCamera
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInUltraWideCamera
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInWideAngleCamera
import platform.AVFoundation.AVCaptureDeviceTypeContinuityCamera
import platform.AVFoundation.AVCaptureDeviceTypeExternal
import platform.AVFoundation.AVCaptureDeviceWasConnectedNotification
import platform.AVFoundation.AVCaptureDeviceWasDisconnectedNotification
import platform.AVFoundation.AVCaptureInput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionErrorKey
import platform.AVFoundation.AVCaptureSessionInterruptionEndedNotification
import platform.AVFoundation.AVCaptureSessionInterruptionReasonKey
import platform.AVFoundation.AVCaptureSessionRuntimeErrorNotification
import platform.AVFoundation.AVCaptureSessionWasInterruptedNotification
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVErrorUnknown
import platform.AVFoundation.AVFrameRateRange
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.constituentDevices
import platform.AVFoundation.deviceType
import platform.AVFoundation.isVirtualDevice
import platform.AVFoundation.maxAvailableVideoZoomFactor
import platform.AVFoundation.maxExposureTargetBias
import platform.AVFoundation.minAvailableVideoZoomFactor
import platform.AVFoundation.minExposureTargetBias
import platform.AVFoundation.position
import platform.AVFoundation.videoZoomFactor
import platform.AVFoundation.virtualDeviceSwitchOverVideoZoomFactors
import platform.CoreMedia.CMFormatDescriptionGetMediaSubType
import platform.CoreMedia.CMVideoFormatDescriptionGetDimensions
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperatingSystemVersion
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create

/** AVFoundation itself, behind the calls the iOS cameras make. */
internal object AvfCaptureSystem : CaptureSystem {
    override fun devices(): List<CaptureDevice> =
        AVCaptureDeviceDiscoverySession.discoverySessionWithDeviceTypes(
            deviceTypes(), AVMediaTypeVideo, AVCaptureDevicePositionUnspecified)
            .devices
            .filterIsInstance<AVCaptureDevice>()
            .map { describe(it) }

    override fun authorizationStatus(permission: Permission): Long =
        AVCaptureDevice.authorizationStatusForMediaType(
            when (permission) {
                Permission.CAMERA -> AVMediaTypeVideo
                Permission.MICROPHONE -> AVMediaTypeAudio
            })

    override fun watch(listener: SystemListener): AutoCloseable {
        val observers = Observers()
        observers.on(AVCaptureDeviceWasConnectedNotification, null) {
            listener.onDevicesChanged(gone = null)
        }
        observers.on(AVCaptureDeviceWasDisconnectedNotification, null) {
            listener.onDevicesChanged(gone = (it?.`object` as? AVCaptureDevice)?.uniqueID)
        }
        observers.on(UIApplicationDidBecomeActiveNotification, null) { listener.onActive() }
        observers.on(UIApplicationWillEnterForegroundNotification, null) { listener.onActive() }
        return observers
    }

    override fun newSession(
        uniqueId: String,
        format: DeviceFormat?,
        events: SessionEvents,
        inset: String?,
    ): CaptureControl? {
        val device = AVCaptureDevice.deviceWithUniqueID(uniqueId) ?: return null
        val second = inset?.let { AVCaptureDevice.deviceWithUniqueID(it) ?: return null }
        // A device's list of formats is its own and doesn't change, so a format is where
        // discovery saw it.
        val avFormat = if (format == null) {
            null
        } else {
            device.formats.getOrNull(format.index) as? AVCaptureDeviceFormat ?: return null
        }
        return AvfCaptureControl(device, avFormat, events, second)
    }

    override fun insetPartners(uniqueId: String): List<String> {
        if (!atLeastIos(13) || !AVCaptureMultiCamSession.isMultiCamSupported()) return emptyList()
        return AVCaptureDeviceDiscoverySession.discoverySessionWithDeviceTypes(
            deviceTypes(), AVMediaTypeVideo, AVCaptureDevicePositionUnspecified)
            .supportedMultiCamDeviceSets
            .mapNotNull { set -> (set as? Set<*>)?.filterIsInstance<AVCaptureDevice>() }
            .filter { set -> set.any { it.uniqueID == uniqueId } }
            .flatMap { set -> set.map { it.uniqueID } }
            .filter { it != uniqueId }
            .distinct()
    }

    /**
     * The device types discovery looks for on this version of iOS: the built-in lenses and
     * their groups, and cameras plugged in or used through Continuity Camera. Groups are left
     * out before iOS 13, which can't say what lenses a group has; their lenses are listed alone.
     */
    private fun deviceTypes(): List<String> = buildList {
        add(AVCaptureDeviceTypeBuiltInWideAngleCamera)
        add(AVCaptureDeviceTypeBuiltInTelephotoCamera)
        if (atLeastIos(13)) {
            add(AVCaptureDeviceTypeBuiltInUltraWideCamera)
            add(AVCaptureDeviceTypeBuiltInDualCamera)
            add(AVCaptureDeviceTypeBuiltInDualWideCamera)
            add(AVCaptureDeviceTypeBuiltInTripleCamera)
        }
        if (atLeastIos(17)) {
            add(AVCaptureDeviceTypeExternal)
            add(AVCaptureDeviceTypeContinuityCamera)
        }
    }.filterNotNull()

    /** [device] in plain values. */
    private fun describe(device: AVCaptureDevice): CaptureDevice {
        val grouped = atLeastIos(13) && device.isVirtualDevice()
        return CaptureDevice(
            uniqueId = device.uniqueID,
            kind = kindOf(device.deviceType),
            position = when (device.position) {
                AVCaptureDevicePositionBack -> DevicePosition.BACK
                AVCaptureDevicePositionFront -> DevicePosition.FRONT
                else -> DevicePosition.UNSPECIFIED
            },
            name = device.localizedName,
            constituents = if (grouped) {
                device.constituentDevices.filterIsInstance<AVCaptureDevice>()
                    .map { Constituent(it.uniqueID, kindOf(it.deviceType)) }
            } else {
                emptyList()
            },
            switchOverZoomFactors = if (grouped) {
                device.virtualDeviceSwitchOverVideoZoomFactors.filterIsInstance<NSNumber>()
                    .map { it.doubleValue }
            } else {
                emptyList()
            },
            formats = device.formats.filterIsInstance<AVCaptureDeviceFormat>()
                .mapIndexed { index, format -> describe(index, format) },
        )
    }

    /** What kind of camera AVFoundation's device type [type] is. */
    private fun kindOf(type: String?): DeviceKind = when {
        type == null -> DeviceKind.OTHER
        type == AVCaptureDeviceTypeBuiltInWideAngleCamera -> DeviceKind.WIDE_ANGLE
        type == AVCaptureDeviceTypeBuiltInTelephotoCamera -> DeviceKind.TELEPHOTO
        // Read only where they exist, as they're missing from older versions of iOS.
        !atLeastIos(13) -> DeviceKind.OTHER
        type == AVCaptureDeviceTypeBuiltInUltraWideCamera -> DeviceKind.ULTRA_WIDE
        type == AVCaptureDeviceTypeBuiltInDualCamera -> DeviceKind.DUAL
        type == AVCaptureDeviceTypeBuiltInDualWideCamera -> DeviceKind.DUAL_WIDE
        type == AVCaptureDeviceTypeBuiltInTripleCamera -> DeviceKind.TRIPLE
        !atLeastIos(17) -> DeviceKind.OTHER
        type == AVCaptureDeviceTypeExternal -> DeviceKind.EXTERNAL
        type == AVCaptureDeviceTypeContinuityCamera -> DeviceKind.CONTINUITY
        else -> DeviceKind.OTHER
    }
}

/** [format], at [index] in its device's list, in plain values. */
internal fun describe(index: Int, format: AVCaptureDeviceFormat): DeviceFormat {
    val description = format.formatDescription
    val size = CMVideoFormatDescriptionGetDimensions(description)
    return DeviceFormat(
        index = index,
        width = size.useContents { width },
        height = size.useContents { height },
        pixelFormat = CMFormatDescriptionGetMediaSubType(description).toLong(),
        frameRates = format.videoSupportedFrameRateRanges.filterIsInstance<AVFrameRateRange>()
            .map { it.minFrameRate.toFloat()..it.maxFrameRate.toFloat() },
    )
}

/** One camera's capture session, configured, started and stopped on the session queue. */
private class AvfCaptureControl(
    /** The camera. */
    private val device: AVCaptureDevice,
    /** The format to open it in, or null for the session's own choice. */
    private val format: AVCaptureDeviceFormat?,
    /** Where the session's notifications go. */
    events: SessionEvents,
    /** The camera streamed beside it, in a multi-camera session, or null for none. */
    private val second: AVCaptureDevice?,
) : CaptureControl {
    /** The session: one for several cameras where there's a second. */
    private val session = if (second != null) AVCaptureMultiCamSession() else AVCaptureSession()

    /** The second camera's input and output, once it's joined the session. */
    private var inset: AvfInsetOutput? = null

    override val insetFrames: InsetFrames?
        get() = inset

    /** Listens to [session] until [release]. */
    private val observers = observeSession(session, events)

    override fun settings(mainLensFactor: Double): DeviceSettings =
        AvfDeviceSettings(device, mainLensFactor, session)

    /** The active format's horizontal angle of view, its longer side's, narrowed by the zoom. */
    override fun fieldOfView(): Float? =
        device.activeFormat.videoFieldOfView.takeIf { it > 0f }
            ?.let { zoomedFieldOfView(it, device.videoZoomFactor) }

    /** The photo output, once configured with the session's taking it. */
    private var photoOutput: AvfPhotoOutput? = null

    /**
     * Preview layer attached during [configure], before [startRunning] or ARKit takes the camera,
     * handed to the first [previewLayer] call on the main thread.
     */
    @kotlin.concurrent.Volatile
    private var preparedPreview: AVCaptureVideoPreviewLayer? = null

    override val photos: PhotoOutput?
        get() = photoOutput

    override val activeFormat: DeviceFormat
        get() = device.activeFormat.let { describe(device.formats.indexOf(it), it) }

    override val hasMicrophone: Boolean
        get() = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeAudio) != null

    /**
     * The session's one video data output, which a recording and frame analysis share, as a
     * session may take only one.
     */
    private val video =
        SharedVideoOutput(AvfVideoDataOutput(session), dispatchQueue("camera.analysis"))

    override fun recordingOutputs(audio: Boolean): RecordingOutputs? {
        val outputs = AvfRecordingOutputs(session, audio, video)
        if (outputs.isAdded) return outputs
        outputs.close()
        return null
    }

    override val frameOutput: FrameOutput
        get() = video

    override val effectFrames: EffectFrames
        get() = video

    override fun configure(): Configuration = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, error.ptr)
            ?: return Configuration.Failed(error.value?.code ?: AVErrorUnknown)
        session.beginConfiguration()
        try {
            if (!session.canAddInput(input)) return Configuration.Failed(AVErrorUnknown)
            session.addInput(input)
            if (format != null) {
                if (!device.lockForConfiguration(error.ptr)) {
                    return Configuration.Failed(error.value?.code ?: AVErrorUnknown)
                }
                // Which also moves the session to the input's own preset.
                device.activeFormat = format
                device.unlockForConfiguration()
            }
        } finally {
            session.commitConfiguration()
        }
        // The second camera on connections of its own, as a multi-camera session asks; the
        // open camera streams alone where the device can't run both.
        if (second != null) inset = AvfInsetOutput(session as AVCaptureMultiCamSession, second).takeIf { it.add() }
        // Its own configuration, after the camera's format, which it would otherwise reset.
        // Trying the photo preset for Live Photos moves the camera out of a format the app chose,
        // which it's then put back in.
        val chosen = format
        photoOutput = AvfPhotoOutput(session, chosen?.let { asked -> { useFormat(asked) } }).takeIf { it.isAdded }
        preparedPreview = AVCaptureVideoPreviewLayer(session = session).apply {
            val mirrored = device.position == AVCaptureDevicePositionFront
            connection?.let {
                if (it.isVideoMirroringSupported()) {
                    it.automaticallyAdjustsVideoMirroring = false
                    it.videoMirrored = mirrored
                }
            }
        }
        val active = device.activeFormat
        Configuration.Done(
            format = describe(device.formats.indexOf(active), active),
            zoomFactors = device.minAvailableVideoZoomFactor..device.maxAvailableVideoZoomFactor,
            exposureBiases = device.minExposureTargetBias..device.maxExposureTargetBias,
        )
    }

    /** Puts the camera in [chosen], as the app asked. */
    private fun useFormat(chosen: AVCaptureDeviceFormat) {
        if (!device.lockForConfiguration(null)) return
        device.activeFormat = chosen
        device.unlockForConfiguration()
    }

    override fun startRunning() = session.startRunning()

    override fun stopRunning() = session.stopRunning()

    override val isRunning: Boolean
        get() = session.isRunning()

    override val isInterrupted: Boolean
        get() = session.isInterrupted()

    override fun previewLayer(mirrored: Boolean, turnsWithDevice: Boolean): PreviewLayer {
        val existing = preparedPreview
        preparedPreview = null
        return AvfPreviewLayer(session, mirrored, turnsWithDevice, existing)
    }

    override fun release() {
        observers.close()
        video.close()
        photoOutput?.release()
        photoOutput = null
        preparedPreview?.session = null
        preparedPreview = null
        if (session.isRunning()) session.stopRunning()
        session.beginConfiguration()
        session.inputs.filterIsInstance<AVCaptureInput>().forEach { session.removeInput(it) }
        session.commitConfiguration()
    }
}

/**
 * Passes [session]'s interruptions and runtime errors to [events], from the thread AVFoundation
 * posts them on, until the result is closed.
 */
internal fun observeSession(session: AVCaptureSession, events: SessionEvents): AutoCloseable {
    val observers = Observers()
    observers.on(AVCaptureSessionWasInterruptedNotification, session) {
        events.onInterrupted(
            (it?.userInfo?.get(AVCaptureSessionInterruptionReasonKey) as? NSNumber)?.longValue)
    }
    observers.on(AVCaptureSessionInterruptionEndedNotification, session) {
        events.onInterruptionEnded()
    }
    observers.on(AVCaptureSessionRuntimeErrorNotification, session) {
        events.onRuntimeError(
            (it?.userInfo?.get(AVCaptureSessionErrorKey) as? NSError)?.code ?: AVErrorUnknown)
    }
    return observers
}

/** Notification observers on the default center, removed together. */
private class Observers : AutoCloseable {
    /** The center's tokens for each observer. */
    private val tokens = mutableListOf<NSObjectProtocol>()

    /**
     * Calls [block] for each [name] posted by [sender], or by anyone where that's null, on the
     * posting thread.
     */
    fun on(name: String?, sender: Any?, block: (NSNotification?) -> Unit) {
        tokens += NSNotificationCenter.defaultCenter.addObserverForName(name, sender, null, block)
    }

    override fun close() {
        tokens.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        tokens.clear()
    }
}

/** A serial dispatch queue named [label]. */
internal fun dispatchQueue(label: String): SerialQueue {
    // A null attribute makes it serial.
    val queue = dispatch_queue_create(label, null)
    return SerialQueue { block -> dispatch_async(queue, block) }
}

/** The main thread's dispatch queue, where views and layers live. */
internal val mainQueue: SerialQueue = SerialQueue { block ->
    dispatch_async(dispatch_get_main_queue(), block)
}

/** Whether this runs on iOS [major] or later. */
internal fun atLeastIos(major: Long): Boolean =
    NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(
        cValue<NSOperatingSystemVersion> {
            majorVersion = major
            minorVersion = 0
            patchVersion = 0
        })
