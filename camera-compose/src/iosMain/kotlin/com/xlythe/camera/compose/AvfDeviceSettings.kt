@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValue
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readValue
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureExposureModeAutoExpose
import platform.AVFoundation.AVCaptureExposureModeContinuousAutoExposure
import platform.AVFoundation.AVCaptureExposureModeCustom
import platform.AVFoundation.AVCaptureExposureModeLocked
import platform.AVFoundation.AVCaptureFocusModeAutoFocus
import platform.AVFoundation.AVCaptureFocusModeContinuousAutoFocus
import platform.AVFoundation.AVCaptureFocusModeLocked
import platform.AVFoundation.AVCaptureTorchModeOff
import platform.AVFoundation.AVCaptureTorchModeOn
import platform.AVFoundation.AVCaptureWhiteBalanceGains
import platform.AVFoundation.AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance
import platform.AVFoundation.AVCaptureWhiteBalanceModeLocked
import platform.AVFoundation.AVCaptureWhiteBalanceTemperatureAndTintValues
import platform.AVFoundation.ISO
import platform.AVFoundation.deviceWhiteBalanceGainsForTemperatureAndTintValues
import platform.AVFoundation.exposureDuration
import platform.AVFoundation.exposureMode
import platform.AVFoundation.focusMode
import platform.AVFoundation.hasTorch
import platform.AVFoundation.isAdjustingFocus
import platform.AVFoundation.isExposureModeSupported
import platform.AVFoundation.isExposurePointOfInterestSupported
import platform.AVFoundation.isFocusModeSupported
import platform.AVFoundation.isFocusPointOfInterestSupported
import platform.AVFoundation.isLockingFocusWithCustomLensPositionSupported
import platform.AVFoundation.isLockingWhiteBalanceWithCustomDeviceGainsSupported
import platform.AVFoundation.isTorchAvailable
import platform.AVFoundation.isTorchModeSupported
import platform.AVFoundation.isWhiteBalanceModeSupported
import platform.AVFoundation.maxWhiteBalanceGain
import platform.AVFoundation.maxAvailableVideoZoomFactor
import platform.AVFoundation.maxExposureTargetBias
import platform.AVFoundation.minAvailableVideoZoomFactor
import platform.AVFoundation.minExposureTargetBias
import platform.AVFoundation.setExposureMode
import platform.AVFoundation.setExposureModeCustomWithDuration
import platform.AVFoundation.setExposurePointOfInterest
import platform.AVFoundation.setExposureTargetBias
import platform.AVFoundation.setFocusMode
import platform.AVFoundation.setFocusModeLockedWithLensPosition
import platform.AVFoundation.setFocusPointOfInterest
import platform.AVFoundation.setTorchMode
import platform.AVFoundation.setVideoZoomFactor
import platform.AVFoundation.setWhiteBalanceMode
import platform.AVFoundation.setWhiteBalanceModeLockedWithDeviceWhiteBalanceGains
import platform.AVFoundation.videoZoomFactor
import platform.AVFoundation.whiteBalanceMode
import platform.AVFoundation.AVCaptureColorSpace_AppleLog
import platform.AVFoundation.AVCaptureColorSpace_HLG_BT2020
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoStabilizationModeOff
import platform.AVFoundation.AVCaptureVideoStabilizationModePreviewOptimized
import platform.AVFoundation.AVCaptureVideoStabilizationModeStandard
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.activeColorSpace
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMTimeInvalid
import platform.Foundation.NSNumber
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreGraphics.CGPointMake
import platform.Foundation.NSError

/**
 * [device]'s settings, each changed under the device's configuration lock, which AVFoundation
 * needs and which fails while another app holds the camera.
 */
internal class AvfDeviceSettings(
    /** The camera the session runs. */
    private val device: AVCaptureDevice,
    /**
     * The zoom factor at which its wide-angle lens takes over: 1 for a single lens, and for a
     * group that starts at an ultra-wide, the wide lens's switch-over factor.
     */
    override val mainLensFactor: Double,
    /**
     * The session the camera runs in, whose video connections take the stabilization, and which
     * sets the device's colour space itself unless told not to.
     */
    private val session: AVCaptureSession,
) : DeviceSettings {
    override val stabilizations: Set<Stabilization>
        get() {
            val format = device.activeFormat
            // AVFoundation steadies by cropping alone; it offers no mode that moves only the lens.
            val modes = STABILIZATION_MODES.filterValues {
                format.isVideoStabilizationModeSupported(it)
            }.keys
            return if (modes.isEmpty()) emptySet() else modes + Stabilization.OFF
        }

    override fun setStabilization(mode: Stabilization?) {
        val wanted = when (mode) {
            null, Stabilization.OFF -> AVCaptureVideoStabilizationModeOff
            else -> STABILIZATION_MODES.getValue(mode)
        }
        for (output in session.outputs) {
            val connection = (output as? AVCaptureOutput)?.connectionWithMediaType(AVMediaTypeVideo)
            if (connection?.isVideoStabilizationSupported() == true) {
                connection.preferredVideoStabilizationMode = wanted
            }
        }
    }

    override val dynamicRanges: Set<DynamicRange>
        get() {
            val spaces = device.activeFormat.supportedColorSpaces.mapNotNull {
                (it as? NSNumber)?.longValue
            }
            return setOfNotNull(
                DynamicRange.SDR,
                DynamicRange.HDR.takeIf { AVCaptureColorSpace_HLG_BT2020 in spaces },
                DynamicRange.LOG.takeIf { AVCaptureColorSpace_AppleLog in spaces },
            )
        }

    override fun setDynamicRange(range: DynamicRange) {
        // The session picks sRGB or P3 itself for SDR, and would undo HLG or Apple Log.
        session.automaticallyConfiguresCaptureDeviceForWideColor = range == DynamicRange.SDR
        if (range == DynamicRange.SDR) return
        configure {
            device.activeColorSpace = when (range) {
                DynamicRange.HDR -> AVCaptureColorSpace_HLG_BT2020
                else -> AVCaptureColorSpace_AppleLog
            }
        }
    }

    override fun setFrameRate(framesPerSecond: Int?) = configure {
        // An invalid duration puts the format's own rates back.
        val duration = framesPerSecond?.let { CMTimeMake(1, it) } ?: kCMTimeInvalid.readValue()
        device.activeVideoMinFrameDuration = duration
        device.activeVideoMaxFrameDuration = duration
    }

    override val zoomFactors: ClosedFloatingPointRange<Double>
        get() = device.minAvailableVideoZoomFactor..device.maxAvailableVideoZoomFactor

    override val exposureBiases: ClosedFloatingPointRange<Float>
        get() = device.minExposureTargetBias..device.maxExposureTargetBias

    override val focusPointSupported: Boolean
        get() = device.isFocusPointOfInterestSupported() &&
            device.isFocusModeSupported(AVCaptureFocusModeAutoFocus)

    override val exposurePointSupported: Boolean
        get() = device.isExposurePointOfInterestSupported() &&
            device.isExposureModeSupported(AVCaptureExposureModeContinuousAutoExposure)

    override val focusLockSupported: Boolean
        get() = device.isFocusModeSupported(AVCaptureFocusModeLocked)

    override val exposureLockSupported: Boolean
        get() = device.isExposureModeSupported(AVCaptureExposureModeLocked)

    override val hasTorch: Boolean
        get() = device.hasTorch && device.isTorchModeSupported(AVCaptureTorchModeOn)

    override fun setZoomFactor(factor: Double): Double {
        configure { device.setVideoZoomFactor(factor) }
        return device.videoZoomFactor
    }

    override suspend fun setExposureBias(ev: Float) {
        // The camera says when a frame has the bias, a frame or two after it's set; a camera
        // that has stopped streaming never does, and has the bias for when it streams again.
        withTimeoutOrNull(EXPOSURE_FRAME_MILLIS) {
            suspendCancellableCoroutine { continuation ->
                configure {
                    device.setExposureTargetBias(ev) { _ ->
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
            }
        }
    }

    override suspend fun focusAt(
        x: Double,
        y: Double,
        focus: Boolean,
        meter: Boolean,
        holdFocus: Boolean,
        holdExposure: Boolean,
    ): Boolean {
        configure {
            val point = CGPointMake(x, y)
            if (focus) {
                device.setFocusPointOfInterest(point)
                // Focusing once is how AVFoundation focuses at a new point; it holds there after.
                device.setFocusMode(AVCaptureFocusModeAutoFocus)
            }
            if (meter) {
                device.setExposurePointOfInterest(point)
                device.setExposureMode(
                    if (holdExposure) AVCaptureExposureModeAutoExpose
                    else AVCaptureExposureModeContinuousAutoExposure)
            }
        }
        if (!focus) return false
        val settled = focusSettles(scanning = { device.isAdjustingFocus() })
        if (!holdFocus) {
            // Follows the scene again, at the point just focused on.
            configure { device.setFocusMode(AVCaptureFocusModeContinuousAutoFocus) }
        }
        return settled
    }

    override fun setTorch(on: Boolean) {
        if (on && !device.isTorchAvailable()) {
            throw ControlException(
                ControlFailure.Unavailable(
                    UnavailableReason.Interrupted(InterruptionReason.SYSTEM_PRESSURE)))
        }
        configure { device.setTorchMode(if (on) AVCaptureTorchModeOn else AVCaptureTorchModeOff) }
    }

    override fun setFocusLocked(locked: Boolean) = configure {
        device.setFocusMode(
            if (locked) AVCaptureFocusModeLocked else AVCaptureFocusModeContinuousAutoFocus)
    }

    override fun setExposureLocked(locked: Boolean) = configure {
        device.setExposureMode(
            if (locked) AVCaptureExposureModeLocked
            else AVCaptureExposureModeContinuousAutoExposure)
    }

    override val isos: ClosedFloatingPointRange<Float>?
        get() = if (device.isExposureModeSupported(AVCaptureExposureModeCustom)) {
            device.activeFormat.minISO..device.activeFormat.maxISO
        } else {
            null
        }

    override val exposureDurations: ClosedFloatingPointRange<Double>?
        get() = if (device.isExposureModeSupported(AVCaptureExposureModeCustom)) {
            CMTimeGetSeconds(device.activeFormat.minExposureDuration)..
                CMTimeGetSeconds(device.activeFormat.maxExposureDuration)
        } else {
            null
        }

    override val lensPositionSupported: Boolean
        get() = device.isLockingFocusWithCustomLensPositionSupported() &&
            device.isFocusModeSupported(AVCaptureFocusModeLocked)

    override val whiteBalanceGainsSupported: Boolean
        get() = device.isLockingWhiteBalanceWithCustomDeviceGainsSupported()

    override val currentIso: Float
        get() = device.ISO

    override val currentExposureDuration: Double
        get() = CMTimeGetSeconds(device.exposureDuration)

    override fun setCustomExposure(iso: Float, seconds: Double) = configure {
        device.setExposureModeCustomWithDuration(
            CMTimeMakeWithSeconds(seconds, NANOS_PER_SECOND), iso, null)
    }

    override fun setAutoExposure() = configure {
        device.setExposureMode(AVCaptureExposureModeContinuousAutoExposure)
    }

    override fun setLensPosition(position: Float?) = configure {
        if (position == null) {
            device.setFocusMode(AVCaptureFocusModeContinuousAutoFocus)
        } else {
            device.setFocusModeLockedWithLensPosition(position, null)
        }
    }

    override fun setWhiteBalanceTemperature(kelvin: Float?) = configure {
        if (kelvin == null) {
            device.setWhiteBalanceMode(AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance)
        } else {
            val asked = device.deviceWhiteBalanceGainsForTemperatureAndTintValues(
                cValue<AVCaptureWhiteBalanceTemperatureAndTintValues> {
                    temperature = kelvin
                    tint = 0f
                })
            // AVFoundation refuses a gain below 1 or above the camera's highest.
            val highest = device.maxWhiteBalanceGain
            val gains = asked.useContents {
                cValue<AVCaptureWhiteBalanceGains> {
                    redGain = this@useContents.redGain.coerceIn(1f, highest)
                    greenGain = this@useContents.greenGain.coerceIn(1f, highest)
                    blueGain = this@useContents.blueGain.coerceIn(1f, highest)
                }
            }
            device.setWhiteBalanceModeLockedWithDeviceWhiteBalanceGains(gains, null)
        }
    }

    override fun resetManualSettings() = configure {
        if (device.exposureMode == AVCaptureExposureModeCustom &&
            device.isExposureModeSupported(AVCaptureExposureModeContinuousAutoExposure)) {
            device.setExposureMode(AVCaptureExposureModeContinuousAutoExposure)
        }
        if (device.focusMode == AVCaptureFocusModeLocked &&
            device.isFocusModeSupported(AVCaptureFocusModeContinuousAutoFocus)) {
            device.setFocusMode(AVCaptureFocusModeContinuousAutoFocus)
        }
        if (device.whiteBalanceMode == AVCaptureWhiteBalanceModeLocked &&
            device.isWhiteBalanceModeSupported(
                AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance)) {
            device.setWhiteBalanceMode(AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance)
        }
    }

    private companion object {
        /** AVFoundation's stabilization for each of the shared ones it has. */
        val STABILIZATION_MODES = mapOf(
            Stabilization.STANDARD to AVCaptureVideoStabilizationModeStandard,
            Stabilization.PREVIEW to AVCaptureVideoStabilizationModePreviewOptimized,
        )
    }

    /** Runs [change] under [device]'s configuration lock. */
    private fun <T> configure(change: () -> T): T = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (!device.lockForConfiguration(error.ptr)) {
            throw ControlException(
                ControlFailure.Unavailable(
                    UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)),
                error.value?.let { IllegalStateException(it.localizedDescription) })
        }
        try {
            change()
        } finally {
            device.unlockForConfiguration()
        }
    }
}

/**
 * Whether the focus scan [scanning] reports settles in time: it starts within
 * [FOCUS_SCAN_START_MILLIS], where a camera already focused there doesn't start one, and stops
 * within [FOCUS_SETTLE_MILLIS] of the request, as long as camera-view gives a focus on Android.
 */
internal suspend fun focusSettles(scanning: () -> Boolean): Boolean =
    withTimeoutOrNull(FOCUS_SETTLE_MILLIS) {
        val began = withTimeoutOrNull(FOCUS_SCAN_START_MILLIS) {
            while (!scanning()) delay(FOCUS_POLL_MILLIS)
        } != null
        if (began) {
            while (scanning()) delay(FOCUS_POLL_MILLIS)
        }
        true
    } ?: false

/** How long a focus scan takes to start, at most, before the camera is taken to be focused. */
internal const val FOCUS_SCAN_START_MILLIS = 300L

/** How long a focus has to settle before it's taken as not found, as on Android. */
internal const val FOCUS_SETTLE_MILLIS = 3_000L

/** How often a focus scan is looked at: about once a frame. */
private const val FOCUS_POLL_MILLIS = 16L

/** The timescale an exposure time is handed to AVFoundation on: nanoseconds. */
private const val NANOS_PER_SECOND = 1_000_000_000

/** How long an exposure bias takes to reach a frame, at most, on a camera that's streaming. */
private const val EXPOSURE_FRAME_MILLIS = 1_000L
