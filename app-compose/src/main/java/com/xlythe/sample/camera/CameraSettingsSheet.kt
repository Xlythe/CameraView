package com.xlythe.sample.camera

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HdrOn
import androidx.compose.material.icons.filled.MotionPhotosOn
import androidx.compose.material.icons.filled.RawOn
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.VideoSettings
import androidx.compose.material.icons.filled.VideoStable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.xlythe.compose.camera.AspectRatio
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.CameraState
import com.xlythe.compose.camera.DynamicRange
import com.xlythe.compose.camera.PictureFormat
import com.xlythe.view.camera.CameraLens
import com.xlythe.view.camera.CameraView

/** The frame rates offered beside Auto, those the camera records at. */
val FRAME_RATES = listOf(24, 30, 60)

/** Auto, then each of [FRAME_RATES] the camera lists. */
fun offeredFrameRates(supported: List<Int>): List<Int> =
    listOf(CameraView.VIDEO_FRAME_RATE_AUTO) + FRAME_RATES.filter { it in supported }

/**
 * The camera's settings: the few a camera app keeps out of the way, in a sheet. Each row shows
 * only where the camera can do it, and each change reaches the camera at once; the settings are
 * saved, so they survive a rotation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraSettingsSheet(settings: CameraSettings, state: CameraState, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text("Settings", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 24.dp, bottom = 8.dp))

            TitleRow(Icons.Default.AspectRatio, "Aspect ratio")
            // Auto takes the view's shape: full screen.
            Choices(
                listOf(AspectRatio.RATIO_4_3 to "4:3", AspectRatio.RATIO_16_9 to "16:9",
                    AspectRatio.RATIO_1_1 to "1:1", AspectRatio.VIEW to "Full"),
                chosen = if (settings.aspectRatio == AspectRatio.AUTO) AspectRatio.VIEW
                    else settings.aspectRatio,
            ) { settings.aspectRatio = it }

            if (state.lenses.isNotEmpty()) {
                // Auto, then each of the camera's lenses, widest first. A lens of the other camera
                // is kept for when it's back, and shows as Auto meanwhile.
                TitleRow(Icons.Default.Camera, "Lens")
                Choices(listOf<Pair<CameraLens?, String>>(null to "Auto")
                        + state.lenses.map { it to lensLabel(it) },
                    chosen = settings.lens?.takeIf { it in state.lenses }) { settings.lens = it }
            }

            // HDR and RAW are each a picture format, so turning one on turns the other off. HDR is
            // Ultra HDR pictures and HDR video, each where this lens can.
            val ultraHdr = PictureFormat.ULTRA_HDR in state.supportedPictureFormats
            val hdrVideo = DynamicRange.HDR in state.supportedDynamicRanges
            if (ultraHdr || hdrVideo) {
                SwitchRow(Icons.Default.HdrOn, "HDR",
                    settings.pictureFormat == PictureFormat.ULTRA_HDR
                        || settings.dynamicRange == DynamicRange.HDR) { on ->
                    settings.pictureFormat = if (on && ultraHdr) PictureFormat.ULTRA_HDR
                        else PictureFormat.JPEG
                    settings.dynamicRange =
                        if (on && hdrVideo) DynamicRange.HDR else DynamicRange.SDR
                }
            }
            if (PictureFormat.RAW_JPEG in state.supportedPictureFormats) {
                SwitchRow(Icons.Default.RawOn, "RAW",
                    settings.pictureFormat == PictureFormat.RAW_JPEG) { on ->
                    settings.pictureFormat = if (on) PictureFormat.RAW_JPEG else PictureFormat.JPEG
                    if (on) {
                        settings.dynamicRange = DynamicRange.SDR
                    }
                }
            }
            if (state.isMotionPhotoSupported) {
                SwitchRow(Icons.Default.MotionPhotosOn, "Motion photos",
                    settings.motionPhotoEnabled) { settings.motionPhotoEnabled = it }
            }

            val rates = offeredFrameRates(state.supportedVideoFrameRates)
            if (rates.size > 1) {
                TitleRow(Icons.Default.VideoSettings, "Video frame rate")
                val labels = rates.map {
                    it to if (it == CameraView.VIDEO_FRAME_RATE_AUTO) "Auto" else "$it"
                }
                Choices(labels, chosen = settings.videoFrameRate.takeIf { it in rates }
                    ?: CameraView.VIDEO_FRAME_RATE_AUTO) { settings.videoFrameRate = it }
            }
            if (state.isStabilizationSupported) {
                SwitchRow(Icons.Default.VideoStable, "Stabilization",
                    settings.stabilizationEnabled) { settings.stabilizationEnabled = it }
            }
            // Records the voices in a video as a robot's.
            SwitchRow(Icons.Default.SmartToy, "Robot voice",
                settings.voice == CameraView.VOICE_ROBOT) {
                settings.voice = if (it) CameraView.VOICE_ROBOT else CameraView.VOICE_NONE
            }
            SwitchRow(Icons.Default.GridOn, "Grid", settings.gridEnabled) {
                settings.gridEnabled = it
            }
        }
    }
}

/** A lens by its 35 mm-equivalent focal length, such as 24 mm, or else its zoom ratio. */
private fun lensLabel(lens: CameraLens): String =
    if (lens.equivalentFocalLength > 0) "${lens.equivalentFocalLength} mm"
    else "%.1fx".format(lens.zoomRatio)

/** A setting's name, with its icon, over its choices. */
@Composable
private fun TitleRow(icon: ImageVector, title: String) {
    ListItem(
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(title) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** A setting that's on or off. */
@Composable
private fun SwitchRow(icon: ImageVector, title: String, on: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(title) },
        trailingContent = { Switch(checked = on, onCheckedChange = onChange) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** A setting's few choices, as a segmented row. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> Choices(choices: List<Pair<T, String>>, chosen: T, onChoose: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 24.dp, bottom = 8.dp),
    ) {
        choices.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = value == chosen,
                onClick = { onChoose(value) },
                shape = SegmentedButtonDefaults.itemShape(index, choices.size),
            ) {
                Text(label, maxLines = 1)
            }
        }
    }
}
