package com.xlythe.sample.camera

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A message in the conversation: text, or a photo's or video's uri. */
private data class Message(
    val text: String? = null,
    val capture: Uri? = null,
    val video: Boolean = false,
    val sent: Boolean,
)

/** The conversation so far, before anything is sent. */
private val SEED = listOf(
    Message("Are you at the market yet?", sent = false),
    Message("Just got here", sent = true),
    Message("Send me a picture of the flowers!", sent = false),
)

/** Marks a sent message that's a photo's uri rather than text. */
private const val PHOTO = "photo:"

/** Marks a sent message that's a video's uri rather than text. */
private const val VIDEO = "video:"

/** The longest video, since a chat's videos are short. */
private const val MAX_VIDEO_DURATION_MILLIS = 10_000L

/** What waits in the chat camera's preview to be sent or thrown away. */
private enum class Waiting { NOTHING, PHOTO, VIDEO }

/**
 * A messaging app's conversation. The camera button opens the camera in place of the keyboard,
 * at its height, as messaging apps do; a photo or video sent from it goes into the conversation,
 * and [onView] opens it in the viewer. Tapping the message box brings the keyboard back, and back
 * closes the camera. The rest is scenery: a few messages, and a box to type more.
 */
@Composable
fun ChatScreen(onView: (Uri) -> Unit) {
    val context = LocalContext.current
    // What's been sent, each text or a capture's uri, saved across a rotation.
    var sent by rememberSaveable { mutableStateOf(listOf<String>()) }
    var draft by rememberSaveable { mutableStateOf("") }
    var cameraOpen by rememberSaveable { mutableStateOf(false) }
    val hasCamera = remember {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val keyboardHeight = rememberKeyboardHeight()
    // A tap on the box brings the keyboard back, which takes the camera's place once it has slid
    // all the way up over it, so the box stays where it is.
    val keyboardBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    val keyboardUp = keyboardBottom > 0 && keyboardBottom >= with(LocalDensity.current) {
        keyboardHeight.roundToPx()
    }
    LaunchedEffect(keyboardUp) {
        if (keyboardUp) {
            cameraOpen = false
        }
    }
    BackHandler(enabled = cameraOpen) { cameraOpen = false }
    val messages = SEED + sent.map {
        when {
            it.startsWith(PHOTO) -> Message(capture = it.removePrefix(PHOTO).toUri(), sent = true)
            it.startsWith(VIDEO) ->
                Message(capture = it.removePrefix(VIDEO).toUri(), video = true, sent = true)
            else -> Message(it, sent = true)
        }
    }
    val list = rememberLazyListState()
    LaunchedEffect(messages.size) { list.animateScrollToItem(messages.size - 1) }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages) { message -> Bubble(message, onView) }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (hasCamera) {
                IconButton(onClick = {
                    focus.clearFocus()
                    keyboard?.hide()
                    cameraOpen = true
                }) {
                    Icon(Icons.Default.PhotoCamera, contentDescription = "Camera",
                        tint = if (cameraOpen) MaterialTheme.colorScheme.primary
                            else LocalContentColor.current)
                }
            }
            TextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Message") },
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent),
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            IconButton(onClick = {
                if (draft.isNotBlank()) {
                    sent = sent + draft
                    draft = ""
                }
            }) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send message")
            }
        }
        if (cameraOpen) {
            ChatCamera(
                onSend = { uri, video -> sent = sent + ((if (video) VIDEO else PHOTO) + uri) },
                modifier = Modifier.fillMaxWidth().height(keyboardHeight),
            )
        } else {
            // The keyboard draws over the window, so the chat makes room for it, or for the
            // navigation bar while it's shut.
            Spacer(Modifier.windowInsetsBottomHeight(
                WindowInsets.ime.union(WindowInsets.navigationBars)))
        }
    }
}

/**
 * How tall the keyboard was when it last opened, the navigation bar under it included, since the
 * camera reaches under the bar as the keyboard does; or, until it has opened, a guess.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun rememberKeyboardHeight(): Dp {
    val density = LocalDensity.current
    // Where an opening keyboard ends, rather than where it is as it slides in.
    val opening = WindowInsets.imeAnimationTarget.getBottom(density)
    val navigationBar = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var opened by remember { mutableStateOf<Dp?>(null) }
    LaunchedEffect(opening) {
        if (opening > 0) {
            opened = with(density) { opening.toDp() }
        }
    }
    return opened ?: ((if (landscape) 180.dp else 280.dp) + navigationBar)
}

/** A message's bubble: received on the start side, sent on the end, a capture as itself. */
@Composable
private fun Bubble(message: Message, onView: (Uri) -> Unit) {
    Box(Modifier.fillMaxWidth(),
        contentAlignment = if (message.sent) Alignment.CenterEnd else Alignment.CenterStart) {
        val capture = message.capture
        if (capture != null) {
            val context = LocalContext.current
            // The longer side, so the thumbnail fills the bubble without being stretched.
            val size = with(LocalDensity.current) { 267.dp.roundToPx() }
            val thumbnail by produceState<ImageBitmap?>(null, capture) {
                value = withContext(Dispatchers.IO) { loadThumbnail(context, capture, size) }
                    ?.asImageBitmap()
            }
            Box(Modifier.size(width = 200.dp, height = 267.dp).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable { onView(capture) },
                contentAlignment = Alignment.Center) {
                thumbnail?.let {
                    Image(it,
                        contentDescription = if (message.video) "A video you sent"
                            else "A photo you sent",
                        contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
                if (message.video) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.White,
                        modifier = Modifier.size(56.dp).clip(CircleShape).background(ControlFill)
                            .padding(12.dp))
                }
            }
        } else {
            Text(
                message.text.orEmpty(),
                style = MaterialTheme.typography.bodyLarge,
                color = if (message.sent) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.widthIn(max = 280.dp).clip(RoundedCornerShape(20.dp))
                    .background(if (message.sent) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

/**
 * The chat's camera, in place of the keyboard. Until the camera and microphone are allowed it
 * asks for them, as the View sample's CameraFragment does; then [ChatCameraControls] takes over.
 */
@Composable
private fun ChatCamera(onSend: (uri: Uri, video: Boolean) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // Counts the user's answers, so the check below runs again after each.
    var answers by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { answers++ }
    // The black reaches under the navigation bar, as the keyboard does; the camera and its
    // controls stay above it.
    Box(modifier.background(Color.Black).navigationBarsPadding()) {
        key(answers) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                ChatCameraControls(onSend)
            } else {
                PermissionPrompt(onAllow = { launcher.launch(cameraPermissions()) })
            }
        }
    }
}

/**
 * The camera, with a tap to take a photo and a hold to record a video of up to ten seconds.
 * Either waits in the preview to be sent or thrown away; once sent it's filed in the gallery and
 * handed to [onSend].
 */
@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
@Composable
private fun ChatCameraControls(onSend: (uri: Uri, video: Boolean) -> Unit) {
    val context = LocalContext.current
    val settings = rememberCameraSettings {
        imageConfirmationEnabled = true
        videoConfirmationEnabled = true
        maxVideoDuration = MAX_VIDEO_DURATION_MILLIS
    }
    val controller = rememberCameraController()
    val recording = controller.state?.isRecording == true
    var waiting by remember { mutableStateOf(Waiting.NOTHING) }
    // How far the recording is through its ten seconds.
    val progress = remember { Animatable(0f) }
    LaunchedEffect(recording) {
        if (recording) {
            progress.animateTo(1f, tween(MAX_VIDEO_DURATION_MILLIS.toInt(), easing = LinearEasing))
        } else {
            progress.snapTo(0f)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Camera(
            settings = settings,
            controller = controller,
            modifier = Modifier.fillMaxSize(),
            onImageConfirmation = { waiting = Waiting.PHOTO },
            onVideoConfirmation = { waiting = Waiting.VIDEO },
            onImageSaved = { uri -> onSend(uri, false) },
            onVideoSaved = { uri -> onSend(uri, true) },
            onImageCaptureFailed = { toast(context, "Couldn't save that") },
            onVideoCaptureFailed = { toast(context, "Couldn't save that") },
        )
        if (recording) {
            val seconds = (progress.value * MAX_VIDEO_DURATION_MILLIS / 1000).toLong()
            Text("00:${twoDigits(seconds)}", color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 16.dp)
                    .clip(RoundedCornerShape(14.dp)).background(RecordRed)
                    .padding(horizontal = 12.dp, vertical = 4.dp))
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(progress.value).height(4.dp)
                .background(RecordRed))
        }
        if (waiting == Waiting.NOTHING) {
            Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp).size(64.dp)
                    .clip(CircleShape).border(4.dp, Color.White, CircleShape)
                    .semantics {
                        role = Role.Button
                        contentDescription = "Take a photo, or hold to record a video"
                        onClick { controller.takePicture(); true }
                    }
                    .pointerInput(controller) {
                        // When the hold started its recording, or 0 for a tap.
                        var recordingSince = 0L
                        detectTapGestures(
                            onTap = { controller.takePicture() },
                            onLongPress = {
                                recordingSince = SystemClock.elapsedRealtime()
                                controller.startRecording()
                            },
                            onPress = {
                                tryAwaitRelease()
                                // A recording that reached its ten seconds has stopped already.
                                if (recordingSince > 0 && SystemClock.elapsedRealtime()
                                        - recordingSince < MAX_VIDEO_DURATION_MILLIS) {
                                    controller.stopRecording()
                                }
                                recordingSince = 0L
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(48.dp).clip(CircleShape)
                    .background(if (recording) RecordRed else Color.White))
            }
            Box(Modifier.align(Alignment.BottomEnd).padding(20.dp)) {
                LensToggle(enabled = true) { controller.toggleCamera() }
            }
        } else {
            IconButton(
                onClick = {
                    if (waiting == Waiting.VIDEO) controller.rejectVideo()
                    else controller.rejectPicture()
                    waiting = Waiting.NOTHING
                },
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp).size(48.dp),
                colors = IconButtonDefaults.iconButtonColors(containerColor = ControlFill,
                    contentColor = Color.White),
            ) {
                Icon(Icons.Default.Close, contentDescription = "Throw away")
            }
            FloatingActionButton(
                onClick = {
                    if (waiting == Waiting.VIDEO) controller.confirmVideo()
                    else controller.confirmPicture()
                    waiting = Waiting.NOTHING
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
            }
        }
    }
}
