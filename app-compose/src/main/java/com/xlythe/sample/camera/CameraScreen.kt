package com.xlythe.sample.camera

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer10Select
import androidx.compose.material.icons.filled.Timer3Select
import androidx.compose.material.icons.filled.TimerOff
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.CameraController
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.CameraState
import com.xlythe.compose.camera.Flash
import com.xlythe.compose.camera.Gesture
import com.xlythe.compose.camera.PanoramaMode
import com.xlythe.compose.camera.Permissions
import com.xlythe.compose.camera.PhotoMode
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings
import com.xlythe.view.camera.Bracket
import com.xlythe.view.camera.CameraReadings
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Suggestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ln

/** The modes camera apps offer, in the order the row shows them. */
enum class CameraMode(val label: String, val photoMode: PhotoMode) {
    NIGHT("Night", PhotoMode.NIGHT),
    PORTRAIT("Portrait", PhotoMode.BACKGROUND_BLUR),
    PHOTO("Photo", PhotoMode.NONE),
    BRACKET("Bracket", PhotoMode.NONE),
    VIDEO("Video", PhotoMode.NONE),
    PANORAMA("Panorama", PhotoMode.NONE);

    /**
     * Whether the timer counts this mode's pictures down. A recording or a sweep starts at the
     * tap, and the camera takes a bracket at once.
     */
    val countsDown: Boolean get() = this != VIDEO && this != PANORAMA && this != BRACKET
}

/**
 * The modes a lens offers: Night and Portrait where it has their photo modes, and Photo, Bracket,
 * Video and Panorama on every lens.
 */
fun offeredModes(supportedPhotoModes: Set<PhotoMode>): List<CameraMode> =
    CameraMode.entries.filter {
        it.photoMode == PhotoMode.NONE || it.photoMode in supportedPhotoModes
    }

/** The self-timer's delays, in the order the timer button steps through them. */
val TIMER_DELAYS = listOf(0L, 3_000L, 10_000L)

/** The self-timer's delay after this one, round to off. */
fun nextTimerDelay(delayMillis: Long): Long =
    TIMER_DELAYS.getOrNull(TIMER_DELAYS.indexOf(delayMillis) + 1) ?: TIMER_DELAYS[0]

/** Behind each control over the preview, dark enough that white reads over a white scene. */
internal val ControlFill = Color(0x8C000000)

/** Fades the preview darker towards the camera's bars. */
private val Scrim = Color(0x99000000)

/** The recording's time, and the record button. */
internal val RecordRed = Color(0xFFE53935)

/** An icon that's on, such as Pro while its panel shows. */
private val Lit = Color(0xFFFFD54F)

/**
 * A full-screen camera app: modes (Night, Portrait, Photo, Video, Panorama), the camera's zoom
 * presets, flash, a self-timer, a pro panel, a short settings sheet, and the last capture, which
 * opens the viewer through [onView].
 */
@Composable
fun CameraScreen(onView: (Uri) -> Unit) {
    val context = LocalContext.current
    // Counts the user's answers, so the check below runs again after each.
    var answers by remember { mutableIntStateOf(0) }
    val permissions = remember { cameraPermissions() }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { answers++ }
    LaunchedEffect(Unit) {
        if (!hasCameraPermissions(context)) {
            launcher.launch(permissions)
        }
    }
    key(answers) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            CameraContent(onView)
        } else {
            PermissionPrompt(onAllow = { launcher.launch(permissions) })
        }
    }
}

/** What the camera asks for: the library's required permissions, and its optional ones. */
internal fun cameraPermissions(): Array<String> =
    (Permissions.REQUIRED_PERMISSIONS + Permissions.OPTIONAL_PERMISSIONS).distinct().toTypedArray()

private fun hasCameraPermissions(context: Context): Boolean =
    listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

/** Asks for the camera and microphone, which the camera can't open without. */
@Composable
internal fun PermissionPrompt(onAllow: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().background(Color.Black).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Default.CameraAlt, contentDescription = null, tint = Color.White,
            modifier = Modifier.size(48.dp))
        Text("Allow the camera and microphone to take pictures and videos.",
            color = Color.White, style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = 16.dp))
        Button(onClick = onAllow, modifier = Modifier.padding(top = 24.dp)) { Text("Allow") }
    }
}

@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
@Composable
private fun CameraContent(onView: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Hoisted and saved, so the lens, zoom and settings survive a rotation.
    val settings = rememberCameraSettings {
        // A swipe up or down, or two taps, switches lenses; a long press holds exposure and focus.
        gestures = setOf(Gesture.SWIPE_VERTICAL, Gesture.DOUBLE_TAP, Gesture.LONG_PRESS_LOCK)
        animateZoom = true
        // Documents and text are noticed while framing, with actions offered beside them. Codes
        // are the scanner's.
        detections = Suggestion.DOCUMENT or Suggestion.TEXT
    }
    val controller = rememberCameraController()
    val state = controller.state
    var mode by rememberSaveable { mutableStateOf(CameraMode.PHOTO) }
    var proWanted by rememberSaveable { mutableStateOf(false) }
    var settingsShown by rememberSaveable { mutableStateOf(false) }
    var lastCapture by rememberSaveable { mutableStateOf<Uri?>(null) }
    // While a night picture, a panorama or a bracket is processed, the shutter rings.
    var busy by remember { mutableStateOf(false) }
    var bracketing by remember { mutableStateOf(false) }
    var readings by remember { mutableStateOf<CameraReadings?>(null) }
    val blink = remember { Animatable(0f) }

    // A lens without the chosen mode, such as a front camera without Night, takes pictures.
    val offered = state?.let { offeredModes(it.supportedPhotoModes) }
    LaunchedEffect(offered) {
        if (offered != null && mode !in offered) {
            mode = CameraMode.PHOTO
        }
    }
    LaunchedEffect(mode) {
        settings.photoMode = mode.photoMode
        // The timer counts pictures down; a recording, a sweep or a bracket starts at the tap.
        if (!mode.countsDown) {
            settings.captureDelayMillis = 0
        }
        if (mode != CameraMode.VIDEO) {
            settings.torchEnabled = false
        }
    }
    // A photo mode, and a panorama, take the camera's exposure into their own hands.
    val proShown = proWanted && state != null && proControlsOffered(state)
        && (mode == CameraMode.PHOTO || mode == CameraMode.VIDEO)
    val recording = state?.isRecording == true
    val sweeping = state?.isCapturingPanorama == true
    // Nothing else may change while a recording, a sweep or a bracket runs.
    val changesAllowed = !recording && !sweeping && !bracketing
    KeepStillWhile(sweeping)

    val onShutter: () -> Unit = {
        when (mode) {
            CameraMode.VIDEO ->
                if (recording) controller.stopRecording() else controller.startRecording()
            CameraMode.PANORAMA -> if (sweeping) {
                controller.stopPanorama()
                busy = true
            } else {
                val started = controller.startPanorama(PanoramaMode.PANORAMA,
                    onSaved = { uri -> busy = false; lastCapture = uri },
                    onFailed = { busy = false; toast(context, "Couldn't save that") })
                if (!started) {
                    toast(context, "This phone can't sweep a panorama")
                }
            }
            // Three pictures two stops apart, for an HDR merge, each filed in the gallery; the
            // metered one becomes the last capture.
            CameraMode.BRACKET -> if (!bracketing) {
                bracketing = true
                busy = true
                controller.takeBracket(Bracket.exposure(-2f, 0f, 2f),
                    onImageSaved = { uri, step -> if (abs(step) < 0.1f) lastCapture = uri },
                    onFinished = { count ->
                        bracketing = false
                        busy = false
                        toast(context, if (count > 0) "Bracketed $count pictures"
                            else "Couldn't save that")
                    })
            }
            else -> scope.launch { controller.capturePicture() }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        val landscape = maxWidth > maxHeight
        Camera(
            settings = settings,
            controller = controller,
            modifier = Modifier.fillMaxSize(),
            onShutter = {
                // The library plays the click; blinking the preview shows the moment too.
                scope.launch {
                    blink.snapTo(1f)
                    blink.animateTo(0f, tween(150))
                }
                if (mode == CameraMode.NIGHT) {
                    busy = true
                }
            },
            onImageSaved = { uri -> busy = false; lastCapture = uri },
            onVideoSaved = { uri -> lastCapture = uri },
            onImageCaptureFailed = { busy = false; toast(context, "Couldn't save that") },
            onVideoCaptureFailed = { toast(context, "Couldn't save that") },
            // The camera reports what it chooses only while the pro panel shows.
            onReadings = { r: CameraReadings -> readings = r }.takeIf { proShown },
            // What the camera notices gets its actions drawn beside it.
            onCreateSuggestionActions = { suggestion, menu ->
                addSuggestionActions(suggestion, menu)
            },
            onSuggestionActionClicked = { suggestion, item ->
                onSuggestionAction(context, suggestion, item, onScan = {
                    // A document's picture opens in the viewer, where it can be cropped.
                    scope.launch {
                        val result = controller.capturePicture()
                        if (result is CaptureResult.Success) {
                            lastCapture = result.uri
                            onView(result.uri)
                        }
                    }
                })
            },
        )
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = blink.value }.background(Color.Black))

        val settingsButton: @Composable () -> Unit = {
            BarButton(Icons.Default.Settings, "Settings", enabled = changesAllowed) {
                settingsShown = true
            }
        }
        val topButtons: @Composable () -> Unit = {
            TopButtons(settings, state, mode, proShown, onPro = { proWanted = !proWanted })
        }
        val pro: @Composable () -> Unit = {
            if (proShown) {
                state?.let { ProControls(settings, it, readings) }
            }
        }
        val zoom: @Composable () -> Unit = { ZoomPresets(settings, state, vertical = landscape) }
        val modes: @Composable () -> Unit = {
            ModeTabs(offered.orEmpty(), mode, enabled = changesAllowed,
                vertical = landscape, onMode = { mode = it })
        }
        val bar: @Composable () -> Unit = {
            LastCapture(lastCapture, controller, state, onView)
            Shutter(mode, active = recording || sweeping, busy = busy, onClick = onShutter)
            LensToggle(enabled = changesAllowed) { controller.toggleCamera() }
        }
        if (landscape) {
            Row(Modifier.fillMaxHeight().align(Alignment.CenterStart)
                .background(Brush.horizontalGradient(listOf(Scrim, Color.Transparent)))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                .padding(start = 4.dp, end = 24.dp, top = 8.dp, bottom = 8.dp)) {
                Column(Modifier.fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    settingsButton()
                    Spacer(Modifier.weight(1f))
                    topButtons()
                }
            }
            Box(Modifier.align(Alignment.BottomStart)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Start + WindowInsetsSides.Bottom))
                .padding(start = 72.dp).width(320.dp)) { pro() }
            Row(Modifier.fillMaxHeight().align(Alignment.CenterEnd)
                .background(Brush.horizontalGradient(listOf(Color.Transparent, Scrim)))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.End + WindowInsetsSides.Vertical))
                .padding(start = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) { zoom() }
                Box(Modifier.padding(horizontal = 8.dp)) { modes() }
                Column(Modifier.fillMaxHeight().width(112.dp).padding(vertical = 24.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally) { bar() }
            }
        } else {
            Row(Modifier.fillMaxWidth().align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Scrim, Color.Transparent)))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 32.dp),
                verticalAlignment = Alignment.CenterVertically) {
                settingsButton()
                Spacer(Modifier.weight(1f))
                topButtons()
            }
            Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Scrim)))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) { pro() }
                zoom()
                Box(Modifier.padding(top = 8.dp)) { modes() }
                Row(Modifier.fillMaxWidth().height(112.dp).padding(horizontal = 32.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) { bar() }
            }
        }
        if (recording) {
            RecordingTime(paused = state?.isRecordingPaused == true,
                modifier = Modifier.align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = if (landscape) 16.dp else 64.dp))
        }
    }
    if (settingsShown && state != null) {
        CameraSettingsSheet(settings, state, onDismiss = { settingsShown = false })
    }
}

/**
 * Keeps the screen on and its orientation still during a sweep. Aiming straight up lays the phone
 * face down, which turns the screen off on a phone that watches for it, and the screen turning
 * with the phone would close the camera halfway round.
 */
@Composable
private fun KeepStillWhile(sweeping: Boolean) {
    val view = LocalView.current
    val activity = LocalActivity.current
    DisposableEffect(sweeping) {
        view.keepScreenOn = sweeping
        activity?.requestedOrientation = if (sweeping) ActivityInfo.SCREEN_ORIENTATION_LOCKED
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onDispose {
            view.keepScreenOn = false
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

/** The top bar's end: flash, the self-timer and Pro, each where it applies. */
@Composable
private fun TopButtons(
    settings: CameraSettings,
    state: CameraState?,
    mode: CameraMode,
    proShown: Boolean,
    onPro: () -> Unit,
) {
    // A photo mode never fires the flash, and a panorama has no moment to fire it at.
    if (state?.hasFlash == true && (mode == CameraMode.PHOTO || mode == CameraMode.VIDEO)) {
        if (mode == CameraMode.VIDEO) {
            val torch = settings.torchEnabled
            BarButton(if (torch) Icons.Default.FlashOn else Icons.Default.FlashOff,
                if (torch) "Torch: on" else "Torch: off") { settings.torchEnabled = !torch }
        } else {
            val (icon, label) = when (settings.flash) {
                Flash.ON -> Icons.Default.FlashOn to "Flash: on"
                Flash.OFF -> Icons.Default.FlashOff to "Flash: off"
                Flash.AUTO -> Icons.Default.FlashAuto to "Flash: auto"
            }
            BarButton(icon, label) {
                settings.flash = when (settings.flash) {
                    Flash.AUTO -> Flash.ON
                    Flash.ON -> Flash.OFF
                    Flash.OFF -> Flash.AUTO
                }
            }
        }
    }
    if (mode.countsDown) {
        val delay = settings.captureDelayMillis
        val (icon, label) = when {
            delay >= TIMER_DELAYS[2] -> Icons.Default.Timer10Select to "Timer: 10 seconds"
            delay > 0 -> Icons.Default.Timer3Select to "Timer: 3 seconds"
            else -> Icons.Default.TimerOff to "Timer: off"
        }
        BarButton(icon, label) { settings.captureDelayMillis = nextTimerDelay(delay) }
    }
    if (state != null && proControlsOffered(state)
        && (mode == CameraMode.PHOTO || mode == CameraMode.VIDEO)) {
        BarButton(Icons.Default.Tune, "Pro controls", lit = proShown, onClick = onPro)
    }
}

/** An icon button over the preview, on a round dark backing so it reads over any scene. */
@Composable
private fun BarButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    lit: Boolean = false,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.padding(2.dp),
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = ControlFill,
            contentColor = if (lit) Lit else Color.White,
            disabledContainerColor = ControlFill,
            disabledContentColor = Color.White.copy(alpha = 0.38f)),
    ) {
        Icon(icon, contentDescription = label)
    }
}

/** A pill of the lens's zoom presets, the nearest to the zoom highlighted, pinch or tap. */
@Composable
private fun ZoomPresets(settings: CameraSettings, state: CameraState?, vertical: Boolean) {
    val presets = state?.zoomPresets.orEmpty()
    // A single stop is no choice at all.
    if (presets.size < 2) {
        return
    }
    // A pinch writes the zoom it reaches into the settings, so the highlight follows it.
    val zoom = settings.zoomRatio ?: 1f
    val nearest = presets.minBy { abs(ln(it.ratio / zoom)) }
    val chips: @Composable () -> Unit = {
        presets.forEach { preset ->
            val chosen = preset == nearest
            Box(
                modifier = Modifier.padding(2.dp).size(40.dp).clip(CircleShape)
                    .background(if (chosen) Color.White.copy(alpha = 0.9f) else Color.Transparent)
                    .clickable { settings.zoomRatio = preset.ratio },
                contentAlignment = Alignment.Center,
            ) {
                Text("${preset.label}x", color = if (chosen) Color.Black else Color.White,
                    style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
    val pill = Modifier.clip(RoundedCornerShape(24.dp)).background(ControlFill).padding(4.dp)
    if (vertical) {
        Column(pill) { chips() }
    } else {
        Row(pill) { chips() }
    }
}

/** The modes, in a pill; the chosen one is dark on white. */
@Composable
private fun ModeTabs(
    modes: List<CameraMode>,
    chosen: CameraMode,
    enabled: Boolean,
    vertical: Boolean,
    onMode: (CameraMode) -> Unit,
) {
    if (modes.isEmpty()) {
        return
    }
    val tabs: @Composable () -> Unit = {
        modes.forEach { mode ->
            val selected = mode == chosen
            Box(
                modifier = Modifier.padding(2.dp).height(32.dp).clip(RoundedCornerShape(16.dp))
                    .background(if (selected) Color.White else Color.Transparent)
                    .clickable(enabled = enabled) { onMode(mode) }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(mode.label, maxLines = 1, overflow = TextOverflow.Visible,
                    color = if (selected) Color.Black.copy(alpha = 0.87f) else Color.White,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
    val pill = Modifier.clip(RoundedCornerShape(20.dp)).background(ControlFill).padding(4.dp)
    if (vertical) {
        Column(pill.verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) { tabs() }
    } else {
        Row(Modifier.padding(horizontal = 8.dp).then(pill)
            .horizontalScroll(rememberScrollState())) { tabs() }
    }
}

/** The last capture, round, opening the viewer; while a video records, pause in its place. */
@Composable
private fun LastCapture(
    uri: Uri?,
    controller: CameraController,
    state: CameraState?,
    onView: (Uri) -> Unit,
) {
    if (state?.isRecording == true) {
        if (state.isRecordingPauseSupported) {
            val paused = state.isRecordingPaused
            IconButton(
                onClick = {
                    if (paused) controller.resumeRecording() else controller.pauseRecording()
                },
                modifier = Modifier.size(56.dp),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = ControlFill, contentColor = Color.White),
            ) {
                Icon(if (paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                    contentDescription = if (paused) "Resume" else "Pause")
            }
        } else {
            Spacer(Modifier.size(56.dp))
        }
        return
    }
    val context = LocalContext.current
    val size = with(LocalDensity.current) { 48.dp.roundToPx() }
    val thumbnail by produceState<ImageBitmap?>(null, uri) {
        value = uri?.let { withContext(Dispatchers.IO) { loadThumbnail(context, it, size) } }
            ?.asImageBitmap()
    }
    Box(
        modifier = Modifier.size(48.dp).clip(CircleShape).background(ControlFill)
            .border(2.dp, Color.White, CircleShape)
            .clickable(enabled = uri != null, role = Role.Button) { uri?.let(onView) }
            .semantics { contentDescription = "Open the last capture" },
    ) {
        thumbnail?.let {
            Image(it, contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

/**
 * The shutter: white for pictures and panoramas, red for video, and a red square to stop while
 * recording or sweeping. It rings while a night picture, a panorama or a bracket is processed.
 */
@Composable
private fun Shutter(mode: CameraMode, active: Boolean, busy: Boolean, onClick: () -> Unit) {
    val label = when (mode) {
        CameraMode.VIDEO -> if (active) "Stop recording" else "Record"
        CameraMode.PANORAMA -> if (active) "Finish the panorama" else "Sweep a panorama"
        CameraMode.BRACKET -> "Take three pictures, two stops apart"
        else -> "Take a picture"
    }
    Box(
        modifier = Modifier.size(80.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (active) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(RecordRed))
        } else {
            Box(Modifier.size(64.dp).clip(CircleShape)
                .background(if (mode == CameraMode.VIDEO) RecordRed else Color.White))
        }
        if (busy) {
            CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp,
                modifier = Modifier.fillMaxSize())
        }
    }
}

/** Switches between the front and back lenses. */
@Composable
internal fun LensToggle(enabled: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(56.dp),
        colors = IconButtonDefaults.iconButtonColors(containerColor = ControlFill,
            contentColor = Color.White, disabledContainerColor = ControlFill,
            disabledContentColor = Color.White.copy(alpha = 0.38f)),
    ) {
        Icon(Icons.Default.Cameraswitch, contentDescription = "Switch lens",
            modifier = Modifier.size(28.dp))
    }
}

/** How long the recording has run, held still while it's paused. */
@Composable
private fun RecordingTime(paused: Boolean, modifier: Modifier = Modifier) {
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(paused) {
        var last = SystemClock.elapsedRealtime()
        while (!paused) {
            delay(250)
            val now = SystemClock.elapsedRealtime()
            elapsed += now - last
            last = now
        }
    }
    val seconds = elapsed / 1000
    Text(
        "${twoDigits(seconds / 60)}:${twoDigits(seconds % 60)}",
        color = Color.White,
        style = MaterialTheme.typography.labelLarge,
        modifier = modifier.clip(RoundedCornerShape(14.dp)).background(RecordRed)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/** A number of minutes or seconds as a clock shows it, as two digits. */
internal fun twoDigits(value: Long): String = value.toString().padStart(2, '0')

internal fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
