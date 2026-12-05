package com.xlythe.sample.camera

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.LensFacing
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings
import com.xlythe.view.camera.CaptureResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** A message in the conversation: text, or a picture's file. */
private data class Message(val text: String? = null, val picture: String? = null, val sent: Boolean)

/** The conversation so far, before anything is sent. */
private val SEED = listOf(
    Message("Are you at the market yet?", sent = false),
    Message("Just got here", sent = true),
    Message("Send me a picture of the flowers!", sent = false),
)

/**
 * A messaging app's conversation, with a camera button that takes a quick photo in a sheet and
 * sends it into the conversation; [onView] opens a sent picture in the viewer. The rest is
 * scenery: a few messages, and a box to type more.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(onView: (Uri) -> Unit) {
    val context = LocalContext.current
    // What's been sent, each text or a picture's path, saved across a rotation.
    var sent by rememberSaveable { mutableStateOf(listOf<String>()) }
    var draft by rememberSaveable { mutableStateOf("") }
    var sheetShown by rememberSaveable { mutableStateOf(false) }
    // Asks for the camera, then opens the sheet. A photo needs no microphone.
    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { granted -> sheetShown = granted }
    val messages = SEED + sent.map {
        if (it.startsWith(PICTURE)) Message(picture = it.removePrefix(PICTURE), sent = true)
        else Message(it, sent = true)
    }
    val list = rememberLazyListState()
    LaunchedEffect(messages.size) { list.animateScrollToItem(messages.size - 1) }

    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages) { message -> Bubble(message, onView) }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) {
                    sheetShown = true
                } else {
                    permission.launch(Manifest.permission.CAMERA)
                }
            }) {
                Icon(Icons.Default.PhotoCamera, contentDescription = "Take a photo")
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
    }
    if (sheetShown && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
        == PackageManager.PERMISSION_GRANTED) {
        // Open all the way, so the shutter shows at once.
        ModalBottomSheet(onDismissRequest = { sheetShown = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            QuickPhoto(
                onSend = { file ->
                    sent = sent + (PICTURE + file.absolutePath)
                    sheetShown = false
                },
                onClose = { sheetShown = false },
            )
        }
    }
}

/** Marks a sent message that's a picture's path rather than text. */
private const val PICTURE = "picture:"

/** A message's bubble: received on the start side, sent on the end, a picture as itself. */
@Composable
private fun Bubble(message: Message, onView: (Uri) -> Unit) {
    Box(Modifier.fillMaxWidth(),
        contentAlignment = if (message.sent) Alignment.CenterEnd else Alignment.CenterStart) {
        val picture = message.picture
        if (picture != null) {
            val context = LocalContext.current
            val uri = remember(picture) { Uri.fromFile(File(picture)) }
            val size = with(LocalDensity.current) { 200.dp.roundToPx() }
            val thumbnail by produceState<ImageBitmap?>(null, uri) {
                value = withContext(Dispatchers.IO) { loadThumbnail(context, uri, size) }
                    ?.asImageBitmap()
            }
            Box(Modifier.size(width = 200.dp, height = 267.dp).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable { onView(uri) }) {
                thumbnail?.let {
                    Image(it, contentDescription = "A picture you sent",
                        contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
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
 * The quick photo: the camera in the sheet. After the shutter the picture shows in the preview,
 * to send or take again; it goes to a file in the app's cache, not the gallery, since it's the
 * chat's to keep.
 */
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
private fun QuickPhoto(onSend: (File) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = rememberCameraSettings {
        lensFacing = LensFacing.BACK
        imageConfirmationEnabled = true
    }
    val controller = rememberCameraController()
    // Whether a picture waits to be sent or taken again.
    var waiting by remember { mutableStateOf(false) }

    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Close") }
            Text("Photo", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            IconButton(onClick = { controller.toggleCamera() }) {
                Icon(Icons.Default.Cameraswitch, contentDescription = "Switch lens")
            }
        }
        Camera(
            settings = settings,
            controller = controller,
            modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f).clip(RoundedCornerShape(24.dp)),
            onImageConfirmation = { waiting = true },
        )
        Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) {
            if (waiting) {
                IconButton(onClick = {
                    controller.rejectPicture()
                    waiting = false
                }, modifier = Modifier.align(Alignment.CenterStart).padding(start = 32.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Take another")
                }
                FloatingActionButton(onClick = { controller.confirmPicture() },
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 32.dp)) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                }
            } else {
                val primary = MaterialTheme.colorScheme.primary
                Box(
                    Modifier.size(72.dp).border(4.dp, primary, CircleShape).padding(8.dp)
                        .clip(CircleShape).background(primary)
                        .semantics { contentDescription = "Take a picture" }
                        .clickable(role = Role.Button) {
                            val file = File(context.cacheDir,
                                "quick-photo-${System.currentTimeMillis()}.jpg")
                            scope.launch {
                                // Returns once the picture is sent or taken again.
                                when (controller.capturePicture(file)) {
                                    is CaptureResult.Success -> onSend(file)
                                    is CaptureResult.Failure -> waiting = false
                                }
                            }
                        },
                )
            }
        }
    }
}
