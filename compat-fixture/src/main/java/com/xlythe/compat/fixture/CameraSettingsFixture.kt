// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.media.AudioDeviceInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.graphics.Color
import com.xlythe.compose.camera.AspectRatio
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.ColorSpace
import com.xlythe.compose.camera.DynamicRange
import com.xlythe.compose.camera.Extension
import com.xlythe.compose.camera.Flash
import com.xlythe.compose.camera.Gesture
import com.xlythe.compose.camera.LensFacing
import com.xlythe.compose.camera.Metering
import com.xlythe.compose.camera.PhotoMode
import com.xlythe.compose.camera.PictureFormat
import com.xlythe.compose.camera.ProcessingLevel
import com.xlythe.compose.camera.Quality
import com.xlythe.compose.camera.StabilizationMode
import com.xlythe.compose.camera.VideoCodec
import com.xlythe.compose.camera.WhiteBalance
import com.xlythe.compose.camera.rememberCameraSettings
import com.xlythe.view.camera.CameraLens
import kotlin.time.Duration

fun cameraSettingsConstructor() {
    read<CameraSettings>(CameraSettings())
}

fun cameraSettingsMembers(value: CameraSettings) {
    read<Quality>(value.quality)
    value.quality = stub<Quality>()
    read<Flash>(value.flash)
    value.flash = stub<Flash>()
    read<LensFacing>(value.lensFacing)
    value.lensFacing = stub<LensFacing>()
    read<Boolean>(value.pinchToZoom)
    value.pinchToZoom = stub<Boolean>()
    read<Set<Gesture>>(value.gestures)
    value.gestures = stub<Set<Gesture>>()
    read<Long?>(value.maxVideoDuration)
    value.maxVideoDuration = stub<Long?>()
    read<Long?>(value.maxVideoSize)
    value.maxVideoSize = stub<Long?>()
    read<Boolean>(value.imageConfirmationEnabled)
    value.imageConfirmationEnabled = stub<Boolean>()
    read<Boolean>(value.videoConfirmationEnabled)
    value.videoConfirmationEnabled = stub<Boolean>()
    read<Boolean>(value.matchPreviewAspectRatioEnabled)
    value.matchPreviewAspectRatioEnabled = stub<Boolean>()
    read<AspectRatio>(value.aspectRatio)
    value.aspectRatio = stub<AspectRatio>()
    read<Float?>(value.zoomRatio)
    value.zoomRatio = stub<Float?>()
    read<Boolean>(value.animateZoom)
    value.animateZoom = stub<Boolean>()
    read<Int>(value.exposureCompensation)
    value.exposureCompensation = stub<Int>()
    read<Boolean>(value.torchEnabled)
    value.torchEnabled = stub<Boolean>()
    read<ColorSpace>(value.colorSpace)
    value.colorSpace = stub<ColorSpace>()
    read<PictureFormat>(value.pictureFormat)
    value.pictureFormat = stub<PictureFormat>()
    read<DynamicRange>(value.dynamicRange)
    value.dynamicRange = stub<DynamicRange>()
    read<PhotoMode>(value.photoMode)
    value.photoMode = stub<PhotoMode>()
    read<Extension>(value.extension)
    value.extension = stub<Extension>()
    read<Int>(value.pictureQuality)
    value.pictureQuality = stub<Int>()
    read<Boolean>(value.stabilizationEnabled)
    value.stabilizationEnabled = stub<Boolean>()
    read<StabilizationMode?>(value.stabilizationMode)
    value.stabilizationMode = stub<StabilizationMode?>()
    read<ProcessingLevel>(value.noiseReduction)
    value.noiseReduction = stub<ProcessingLevel>()
    read<ProcessingLevel>(value.sharpening)
    value.sharpening = stub<ProcessingLevel>()
    read<Boolean>(value.lowLightBoostEnabled)
    value.lowLightBoostEnabled = stub<Boolean>()
    read<Boolean>(value.motionPhotoEnabled)
    value.motionPhotoEnabled = stub<Boolean>()
    read<Int>(value.timeLapseSpeed)
    value.timeLapseSpeed = stub<Int>()
    read<Int>(value.slowMotionFrameRate)
    value.slowMotionFrameRate = stub<Int>()
    read<Boolean>(value.shutterSoundEnabled)
    value.shutterSoundEnabled = stub<Boolean>()
    read<Int>(value.shutterSound)
    value.shutterSound = stub<Int>()
    read<Long>(value.captureDelayMillis)
    value.captureDelayMillis = stub<Long>()
    read<Boolean>(value.gridEnabled)
    value.gridEnabled = stub<Boolean>()
    read<Boolean>(value.levelEnabled)
    value.levelEnabled = stub<Boolean>()
    read<Boolean>(value.barcodeHighlightEnabled)
    value.barcodeHighlightEnabled = stub<Boolean>()
    read<WhiteBalance>(value.whiteBalance)
    value.whiteBalance = stub<WhiteBalance>()
    read<Int?>(value.colorTemperature)
    value.colorTemperature = stub<Int?>()
    read<Int>(value.colorTint)
    value.colorTint = stub<Int>()
    read<Int>(value.iso)
    value.iso = stub<Int>()
    read<Duration?>(value.exposureTime)
    value.exposureTime = stub<Duration?>()
    read<AudioDeviceInfo?>(value.audioInput)
    value.audioInput = stub<AudioDeviceInfo?>()
    read<Float>(value.audioGain)
    value.audioGain = stub<Float>()
    read<Boolean>(value.audioMuted)
    value.audioMuted = stub<Boolean>()
    read<Boolean>(value.windNoiseReductionEnabled)
    value.windNoiseReductionEnabled = stub<Boolean>()
    read<Int>(value.voice)
    value.voice = stub<Int>()
    read<Float>(value.pitch)
    value.pitch = stub<Float>()
    read<Int>(value.microphoneDirection)
    value.microphoneDirection = stub<Int>()
    read<Boolean>(value.exposureLocked)
    value.exposureLocked = stub<Boolean>()
    read<Boolean>(value.whiteBalanceLocked)
    value.whiteBalanceLocked = stub<Boolean>()
    read<Boolean>(value.focusLocked)
    value.focusLocked = stub<Boolean>()
    read<Metering>(value.metering)
    value.metering = stub<Metering>()
    read<Boolean>(value.zebraEnabled)
    value.zebraEnabled = stub<Boolean>()
    read<Float>(value.zebraThreshold)
    value.zebraThreshold = stub<Float>()
    read<Color>(value.zebraColor)
    value.zebraColor = stub<Color>()
    read<Boolean>(value.falseColorEnabled)
    value.falseColorEnabled = stub<Boolean>()
    read<Int>(value.videoFrameRate)
    value.videoFrameRate = stub<Int>()
    read<VideoCodec>(value.videoCodec)
    value.videoCodec = stub<VideoCodec>()
    read<Int>(value.videoBitRate)
    value.videoBitRate = stub<Int>()
    read<Boolean>(value.timecodeEnabled)
    value.timecodeEnabled = stub<Boolean>()
    read<Float?>(value.focusDistance)
    value.focusDistance = stub<Float?>()
    read<Boolean>(value.focusPeakingEnabled)
    value.focusPeakingEnabled = stub<Boolean>()
    read<Color>(value.focusPeakingColor)
    value.focusPeakingColor = stub<Color>()
    read<CameraLens?>(value.lens)
    value.lens = stub<CameraLens?>()
    read<Int>(value.detections)
    value.detections = stub<Int>()
    read<Boolean>(value.locationTaggingEnabled)
    value.locationTaggingEnabled = stub<Boolean>()
}

fun cameraSettingsCompanion() {
    read<Float>(CameraSettings.DEFAULT_ZEBRA_THRESHOLD)
    read<Saver<CameraSettings, *>>(CameraSettings.Saver)
}

@Composable
fun RememberCameraSettingsEveryArgument() {
    read<CameraSettings>(rememberCameraSettings(
        init = stub<CameraSettings.() -> Unit>(),
    ))
}

@Composable
fun RememberCameraSettingsRequiredArguments() {
    read<CameraSettings>(rememberCameraSettings())
}
