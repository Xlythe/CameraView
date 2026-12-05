package com.xlythe.sample.camera

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.LocaleList
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.ClosedCaptionDisabled
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.LensFacing
import com.xlythe.compose.camera.Permissions
import com.xlythe.compose.camera.Quality
import com.xlythe.compose.camera.Video
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings
import com.xlythe.compose.camera.rememberVideoController
import com.xlythe.view.camera.VideoStream
import com.xlythe.view.camera.caption.LiveCaption
import com.xlythe.view.camera.caption.LiveCaptions

/**
 * A video call: the far side fills the screen, your own front camera sits in a tile, and mute,
 * the lens switch, captions and hang up are along the bottom.
 *
 * There is no second phone here, so the far side is the stream this phone sends, played back on
 * itself. A real call sends the stream's bytes over its own connection and plays the other
 * phone's in the same [Video]. Its sound comes back out of this phone's speaker, which is the loop
 * echo cancellation is for.
 */
@Composable
fun CallScreen(onHangUp: () -> Unit) {
    val context = LocalContext.current
    // Counts the user's answers, so the check below runs again after each.
    var answers by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { answers++ }
    LaunchedEffect(Unit) { launcher.launch(Permissions.REQUIRED_PERMISSIONS) }
    key(answers) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            Call(onHangUp)
        }
    }
}

@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
@Composable
private fun Call(onHangUp: () -> Unit) {
    val context = LocalContext.current
    val settings = rememberCameraSettings {
        lensFacing = LensFacing.FRONT
        quality = Quality.MEDIUM
    }
    val cameraController = rememberCameraController()
    val farSide = rememberVideoController()
    var stream by remember { mutableStateOf<VideoStream?>(null) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var captioning by rememberSaveable { mutableStateOf(false) }
    // The latest report of each line of captions, by index.
    val captionLines = remember { mutableStateMapOf<Int, LiveCaption>() }
    val opened = cameraController.state != null

    // A new stream for each lens and each change of mute, as a call sends its own: compressed for
    // what the far side plays, with the microphone's echo, noise and level dealt with.
    LaunchedEffect(opened, settings.lensFacing, muted) {
        if (!opened) {
            return@LaunchedEffect
        }
        stream?.close()
        stream = cameraController.stream(VideoStream.Params.Builder()
            // The far side's capabilities; here, this phone's own.
            .setPlaybackCapabilities(VideoStream.getPlaybackCapabilities())
            // A running stream can't be muted yet (#414), so muting sends a new one without sound.
            .setAudioEnabled(!muted)
            .setEchoCancellationEnabled(true)
            .setNoiseSuppressionEnabled(true)
            .setAutomaticGainControlEnabled(true)
            .build())
    }
    // Plays each new stream once the far side's player has it.
    LaunchedEffect(stream) {
        if (stream != null) {
            farSide.play()
        }
    }
    DisposableEffect(Unit) { onDispose { stream?.close() } }

    // Captions what the microphone hears, as a call captions its near side, translated into a
    // second language set on the phone, if there is one.
    DisposableEffect(captioning) {
        captionLines.clear()
        val captions = if (captioning && LiveCaptions.isSupported(context)) LiveCaptions(context) else null
        captions?.apply {
            if (Build.VERSION.SDK_INT >= 31 && LocaleList.getDefault().size() > 1) {
                setTranslationLanguage(LocaleList.getDefault().get(1))
            }
            setOnLiveCaptionListener(object : LiveCaptions.OnLiveCaptionListener {
                override fun onLiveCaption(caption: LiveCaption) {
                    // A line is reported again as more is heard and when its translation
                    // arrives, so it replaces the line with its index.
                    captionLines[caption.index] = caption
                    captionLines.keys.sorted().dropLast(2).forEach { captionLines.remove(it) }
                }

                override fun onFailed(error: Int) {
                    captioning = false
                }
            })
            start()
        }
        onDispose { captions?.stop() }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // A player for each stream, so a new one starts on a fresh surface.
        key(stream) {
            Video(modifier = Modifier.fillMaxSize(), stream = stream, controller = farSide)
        }
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
            Box(Modifier.align(Alignment.TopEnd).size(width = 108.dp, height = 144.dp)
                .clip(RoundedCornerShape(16.dp))) {
                Camera(settings = settings, controller = cameraController,
                    modifier = Modifier.fillMaxSize())
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (captioning && captionLines.isNotEmpty()) {
                    Text(
                        captionLines.keys.sorted().mapNotNull { captionLines[it] }
                            .joinToString("\n") { line ->
                                line.text + (line.translation?.let { "\n$it" } ?: "")
                            },
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)
                            .clip(RoundedCornerShape(16.dp)).background(Color(0x8C000000))
                            .padding(12.dp),
                    )
                }
                Row(
                    Modifier.clip(RoundedCornerShape(40.dp)).background(Color(0x8C000000))
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CallButton(if (muted) Icons.Default.MicOff else Icons.Default.Mic,
                        if (muted) "Unmute" else "Mute", lit = muted) { muted = !muted }
                    CallButton(Icons.Default.Cameraswitch, "Switch lens") {
                        cameraController.toggleCamera()
                    }
                    if (LiveCaptions.isSupported(context)) {
                        CallButton(
                            if (captioning) Icons.Default.ClosedCaption
                                else Icons.Default.ClosedCaptionDisabled,
                            if (captioning) "Turn captions off" else "Turn captions on",
                            lit = captioning) { captioning = !captioning }
                    }
                    IconButton(
                        onClick = onHangUp,
                        modifier = Modifier.width(72.dp).size(width = 72.dp, height = 56.dp),
                        shape = RoundedCornerShape(28.dp),
                        colors = IconButtonDefaults.iconButtonColors(
                            containerColor = Color(0xFFE53935), contentColor = Color.White),
                    ) {
                        Icon(Icons.Default.CallEnd, contentDescription = "Hang up")
                    }
                }
            }
        }
    }
}

/** A round call control: white on a translucent disc, dark on white while it's on. */
@Composable
private fun CallButton(icon: ImageVector, label: String, lit: Boolean = false, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(56.dp),
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = if (lit) Color.White else Color(0x40FFFFFF),
            contentColor = if (lit) Color.Black else Color.White),
    ) {
        Icon(icon, contentDescription = label)
    }
}
