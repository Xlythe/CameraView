package com.xlythe.sample.camera

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.Permissions
import com.xlythe.compose.camera.Video
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberVideoController
import com.xlythe.view.camera.VideoStream
import kotlinx.coroutines.launch

@Composable
fun StreamDemoScreen() {
    val context = LocalContext.current
    val cameraController = rememberCameraController()
    val videoController = rememberVideoController()
    var videoStream by remember { mutableStateOf<VideoStream?>(null) }
    var hasRequiredPermissions by remember { mutableStateOf(false) }

    val allPermissions = remember { (Permissions.REQUIRED_PERMISSIONS + Permissions.OPTIONAL_PERMISSIONS).distinct().toTypedArray() }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsMap ->
        hasRequiredPermissions = Permissions.REQUIRED_PERMISSIONS.all { permissionsMap[it] == true }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(allPermissions) }

    LaunchedEffect(videoStream) {
        if (videoStream != null) {
            videoController.play()
        }
    }

    Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        // Read so a granted answer shows the camera; checked again here for what it needs.
        if (hasRequiredPermissions
            && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            Box(modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp))) {
                Camera(
                    controller = cameraController,
                    modifier = Modifier.fillMaxSize(),
                    onCameraOpened = {
                        // The picture-in-picture player is on this device, so these are the
                        // receiver's capabilities; its audio plays back out of this device's
                        // speaker, which is what echo cancellation removes from the microphone.
                        videoStream = cameraController.stream(
                            VideoStream.Params.Builder()
                                .setPlaybackCapabilities(VideoStream.getPlaybackCapabilities())
                                .setEchoCancellationEnabled(true)
                                .setNoiseSuppressionEnabled(true)
                                .setAutomaticGainControlEnabled(true)
                                .build()
                        )
                    }
                )
            }

            // PIP Secondary Live Stream, paused and played again with a tap.
            Card(
                modifier = Modifier
                    .size(width = 180.dp, height = 120.dp)
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .clickable {
                        if (videoController.isPlaying) {
                            videoController.pause()
                        } else {
                            videoController.play()
                        }
                    },
                shape = RoundedCornerShape(12.dp),
                elevation = CardDefaults.cardElevation(8.dp)
            ) {
                Video(
                    modifier = Modifier.fillMaxSize(),
                    stream = videoStream,
                    controller = videoController
                )
            }
        } else {
            Button(
                onClick = { permissionLauncher.launch(allPermissions) },
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text("Request Permission")
            }
        }
    }
}
