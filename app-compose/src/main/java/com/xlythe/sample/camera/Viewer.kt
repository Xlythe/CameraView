package com.xlythe.sample.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.xlythe.compose.camera.Media
import com.xlythe.view.camera.MediaTags
import com.xlythe.view.camera.viewer.MediaView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shows any picture, video or recording in the library's [Media], which works out what it is.
 * [onLoaded] hears what it turned out to be, for the app bar to offer what suits it: edit, or
 * look round a sphere, which [gyroscope] does by turning the phone. A play button shows while
 * what plays is paused or has played to its end.
 */
@Composable
fun ViewerDemoScreen(uri: Uri?, gyroscope: Boolean, onLoaded: (type: Int) -> Unit) {
    var status by remember(uri) {
        mutableStateOf(if (uri == null) "Take a picture, or open any picture, video or recording" else "")
    }
    var paused by remember(uri) { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxSize()) {
        Media(
            modifier = Modifier.fillMaxSize(),
            uri = uri,
            gyroscope = gyroscope,
            onLoaded = { type -> status = ""; onLoaded(type) },
            // Media shows that it failed itself.
            onFailed = { status = ""; paused = false },
            onPlaybackStarted = { paused = false },
            onPlaybackPaused = { paused = true },
            onPlaybackEnded = { paused = true },
        )
        if (paused) {
            // It takes no taps, so a tap reaches the media under it and plays it.
            Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(56.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape).padding(12.dp))
        }
        if (status.isNotEmpty()) {
            Text(status, color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.align(Alignment.Center).padding(24.dp))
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

/** Whether turning the phone can look round a sphere. */
fun hasRotationSensor(context: Context): Boolean {
    val sensors = context.getSystemService(SensorManager::class.java) ?: return false
    return sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null
        || sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
}
