package com.xlythe.sample.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.xlythe.compose.camera.Media
import com.xlythe.view.camera.MediaTags
import com.xlythe.view.camera.viewer.MediaView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * Shows any picture, video or recording in the library's [Media], which works out what it is,
 * with a picker to open another. [onEditable] hears the file shown once it turns out to be a
 * picture the editor can edit, and null otherwise.
 */
@Composable
fun ViewerDemoScreen(initialUri: Uri?, onEditable: (Uri?) -> Unit = {}) {
    val context = LocalContext.current
    var uri by remember(initialUri) { mutableStateOf(initialUri) }
    var shown by remember(uri) { mutableStateOf(MediaView.UNKNOWN) }
    var gyroscope by remember { mutableStateOf(false) }
    var status by remember(uri) {
        mutableStateOf(if (uri == null) "Take a picture, or open any picture, video or recording" else "")
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            uri = picked
        }
    }
    val hasRotationSensor = remember { hasRotationSensor(context) }
    LaunchedEffect(uri, shown) { onEditable(uri?.takeIf { isEditable(shown) }) }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            Media(
                modifier = Modifier.fillMaxSize(),
                uri = uri,
                gyroscope = gyroscope,
                onLoaded = { type -> shown = type; status = "" },
                // Media shows that it failed itself.
                onFailed = { status = "" }
            )
            if (status.isNotEmpty()) {
                Text(status, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.align(Alignment.Center).padding(24.dp))
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(onClick = { picker.launch(arrayOf("image/*", "video/*", "audio/*")) }) { Text("Open") }
            if ((shown == MediaView.PHOTOSPHERE || shown == MediaView.SPHERICAL_VIDEO) && hasRotationSensor) {
                Checkbox(checked = gyroscope, onCheckedChange = { gyroscope = it })
                Text("Gyro")
            }
        }
    }
}

/** Whether the editor can edit what a file turned out to be: a still picture of some kind. */
fun isEditable(type: Int): Boolean = type == MediaView.PICTURE || type == MediaView.PANORAMA ||
    type == MediaView.PHOTOSPHERE || type == MediaView.MOTION_PHOTO

/** When, where, what and how special a file is, as its metadata says. */
fun describeMedia(tags: MediaTags): String {
    val parts = mutableListOf<String>()
    tags.title?.let { parts += it }
    listOfNotNull(tags.make, tags.model).joinToString(" ").takeIf { it.isNotEmpty() }?.let { parts += it }
    if (tags.captureTime != -1L) {
        parts += SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(tags.captureTime))
    }
    tags.location?.let { parts += String.format(Locale.US, "%.5f, %.5f", it.latitude, it.longitude) }
    if (tags.gainMap != MediaTags.GAIN_MAP_NONE || tags.videoTransfer == MediaTags.TRANSFER_HLG
        || tags.videoTransfer == MediaTags.TRANSFER_PQ) {
        parts += "HDR"
    }
    if (tags.motionPhoto != null) {
        parts += "Motion photo"
    }
    if (tags.isAnimated) {
        parts += "Animated"
    }
    return if (parts.isEmpty()) "No metadata" else parts.joinToString(" · ")
}

private fun hasRotationSensor(context: Context): Boolean {
    val sensors = context.getSystemService(SensorManager::class.java) ?: return false
    return sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null
        || sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
}
