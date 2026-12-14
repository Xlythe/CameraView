@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValue
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInUltraWideCamera
import platform.AVFoundation.AVCaptureExposureModeAutoExpose
import platform.AVFoundation.AVCaptureExposureModeContinuousAutoExposure
import platform.AVFoundation.AVCaptureExposureModeLocked
import platform.AVFoundation.AVCaptureFocusModeAutoFocus
import platform.AVFoundation.AVCaptureFocusModeContinuousAutoFocus
import platform.AVFoundation.AVCaptureFocusModeLocked
import platform.AVFoundation.AVCaptureTorchModeOff
import platform.AVFoundation.AVCaptureTorchModeOn
import platform.AVFoundation.constituentDevices
import platform.AVFoundation.deviceType
import platform.AVFoundation.hasTorch
import platform.AVFoundation.isAdjustingFocus
import platform.AVFoundation.isExposureModeSupported
import platform.AVFoundation.isExposurePointOfInterestSupported
import platform.AVFoundation.isFocusModeSupported
import platform.AVFoundation.isFocusPointOfInterestSupported
import platform.AVFoundation.isTorchAvailable
import platform.AVFoundation.isTorchModeSupported
import platform.AVFoundation.isVirtualDevice
import platform.AVFoundation.maxAvailableVideoZoomFactor
import platform.AVFoundation.maxExposureTargetBias
import platform.AVFoundation.minAvailableVideoZoomFactor
import platform.AVFoundation.minExposureTargetBias
import platform.AVFoundation.setExposureMode
import platform.AVFoundation.setExposurePointOfInterest
import platform.AVFoundation.setExposureTargetBias
import platform.AVFoundation.setFocusMode
import platform.AVFoundation.setFocusPointOfInterest
import platform.AVFoundation.setTorchMode
import platform.AVFoundation.setVideoZoomFactor
import platform.AVFoundation.videoZoomFactor
import platform.AVFoundation.virtualDeviceSwitchOverVideoZoomFactors
import platform.CoreGraphics.CGPointMake
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSOperatingSystemVersion
import platform.Foundation.NSProcessInfo

/**
 * [device]'s settings, each changed under the device's configuration lock, which AVFoundation
 * needs and which fails while another app holds the camera.
 */
internal class AvfDeviceSettings(
    /** The camera the session runs. */
    private val device: AVCaptureDevice,
) : DeviceSettings {
    override val zoomFactors: ClosedFloatingPointRange<Double>
        get() = device.minAvailableVideoZoomFactor..device.maxAvailableVideoZoomFactor

    override val mainLensFactor: Double = mainLensFactorOf(device)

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

/** How long an exposure bias takes to reach a frame, at most, on a camera that's streaming. */
private const val EXPOSURE_FRAME_MILLIS = 1_000L

/**
 * The zoom factor at which [device]'s wide-angle lens takes over: for a group that starts at an
 * ultra-wide, its first switch-over factor, and otherwise 1, the device's own widest.
 */
private fun mainLensFactorOf(device: AVCaptureDevice): Double {
    if (!atLeastIos13() || !device.isVirtualDevice()) return 1.0
    val widest = device.constituentDevices.filterIsInstance<AVCaptureDevice>().firstOrNull()
    if (widest?.deviceType != AVCaptureDeviceTypeBuiltInUltraWideCamera) return 1.0
    return (device.virtualDeviceSwitchOverVideoZoomFactors.firstOrNull() as? NSNumber)
        ?.doubleValue ?: 1.0
}

/** Whether this runs on iOS 13 or later, where devices group lenses. */
private fun atLeastIos13(): Boolean =
    NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(
        cValue<NSOperatingSystemVersion> {
            majorVersion = 13
            minorVersion = 0
            patchVersion = 0
        })
