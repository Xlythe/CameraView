package com.xlythe.sample.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import kotlin.math.abs
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresPermission
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.BurstMode
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Air
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Exposure
import androidx.compose.material.icons.filled.FaceRetouchingNatural
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MotionPhotosOff
import androidx.compose.material.icons.filled.MotionPhotosOn
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Panorama
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.SlowMotionVideo
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Timelapse
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.Bracket
import com.xlythe.compose.camera.AspectRatio
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Histogram
import com.xlythe.view.camera.Waveform
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.barcodes
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings
import com.xlythe.compose.camera.DynamicRange
import com.xlythe.compose.camera.Gesture
import com.xlythe.compose.camera.PanoramaMode
import com.xlythe.compose.camera.PhotoMode
import com.xlythe.compose.camera.PictureFormat
import com.xlythe.compose.camera.ProcessingLevel
import com.xlythe.compose.camera.StabilizationMode
import com.xlythe.compose.camera.Permissions
import com.xlythe.compose.camera.Video
import com.xlythe.compose.camera.rememberVideoController
import com.xlythe.compose.camera.VideoCodec
import com.xlythe.compose.camera.VideoController
import com.xlythe.view.camera.VideoStream
import com.xlythe.sample.camera.ui.theme.CameraViewTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.xlythe.compose.camera.Media
import com.xlythe.view.camera.MediaTags
import com.xlythe.view.camera.viewer.MediaView
import java.io.File
import java.io.IOException

/** Where a held burst stops on its own, so a button held by accident does not fill the disk. */
private const val MAX_BURST_PICTURES = 50

/** The screens; the editor is reached from the viewer, not the drawer. */
enum class DemoScreen(val title: String, val inDrawer: Boolean = true) {
    SIMPLE("Simple Demo"),
    STREAM("Stream Demo"),
    RESIZING("Resizing Demo"),
    PANORAMA("Panorama Demo"),
    QR_CODE("QR Code Demo"),
    VIEWER("Media Demo"),
    EDITOR("Edit", inDrawer = false)
}

/**
 * The time-lapse speeds the speed button steps through, starting from a normal recording: a crowd
 * at ten times, clouds at thirty, a sunset at a hundred and twenty.
 */
private val TIME_LAPSE_SPEEDS = listOf(1, 10, 30, 120)

/**
 * MainActivity showcases a multi-screen Jetpack Compose application mirroring the Java sample.
 * It features premium dark aesthetics and demonstrates all library capabilities: basic capture, live streaming, dynamic resizing, and barcode scanning.
 */
@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CameraViewTheme(darkTheme = true) {
                val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                var currentScreen by remember { mutableStateOf(DemoScreen.SIMPLE) }
                // The picture the viewer opens on, from the simple demo's last capture.
                var viewerUri by remember { mutableStateOf<Uri?>(null) }
                // The picture the viewer shows, if it is one the editor can edit.
                var editableUri by remember { mutableStateOf<Uri?>(null) }

                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = currentScreen.inDrawer,
                    drawerContent = {
                        ModalDrawerSheet(
                            drawerContainerColor = Color(0xFF1E1E1E),
                            drawerContentColor = Color.White
                        ) {
                            Spacer(Modifier.height(32.dp))
                            Text(
                                text = "Camera Demo",
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                            )
                            Spacer(Modifier.height(16.dp))

                            DemoScreen.entries.filter { it.inDrawer }.forEach { screen ->
                                NavigationDrawerItem(
                                    label = { Text(screen.title, style = MaterialTheme.typography.bodyLarge) },
                                    selected = currentScreen == screen,
                                    onClick = {
                                        currentScreen = screen
                                        scope.launch { drawerState.close() }
                                    },
                                    icon = {
                                        when (screen) {
                                            DemoScreen.SIMPLE -> Icon(Icons.Default.CameraAlt, contentDescription = null)
                                            DemoScreen.STREAM -> Icon(Icons.Default.Videocam, contentDescription = null)
                                            DemoScreen.RESIZING -> Icon(Icons.Default.Transform, contentDescription = null)
                                            DemoScreen.PANORAMA -> Icon(Icons.Default.Panorama, contentDescription = null)
                                            DemoScreen.QR_CODE -> Icon(Icons.Default.QrCode, contentDescription = null)
                                            DemoScreen.VIEWER -> Icon(Icons.Default.PhotoLibrary, contentDescription = null)
                                            DemoScreen.EDITOR -> {}
                                        }
                                    },
                                    modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                                    colors = NavigationDrawerItemDefaults.colors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = Color.White,
                                        selectedIconColor = Color.White,
                                        unselectedTextColor = Color(0xFFB0B0B0),
                                        unselectedIconColor = Color(0xFFB0B0B0)
                                    )
                                )
                            }
                        }
                    }
                ) {
                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        containerColor = Color(0xFF121212),
                        topBar = {
                            // The editor has its own bar, with undo, redo and save.
                            if (currentScreen.inDrawer) CenterAlignedTopAppBar(
                                title = { 
                                    Text(
                                        text = currentScreen.title,
                                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, color = Color.White)
                                    ) 
                                },
                                navigationIcon = {
                                    IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                        Icon(Icons.Default.Menu, contentDescription = "Menu", tint = Color.White)
                                    }
                                },
                                actions = {
                                    val editable = editableUri
                                    if (currentScreen == DemoScreen.VIEWER && editable != null) {
                                        IconButton(onClick = {
                                            viewerUri = editable
                                            currentScreen = DemoScreen.EDITOR
                                        }) {
                                            Icon(Icons.Default.Edit, contentDescription = "Edit", tint = Color.White)
                                        }
                                    }
                                },
                                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                                    containerColor = Color(0xFF1E1E1E)
                                )
                            )
                        }
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                        ) {
                            when (currentScreen) {
                                DemoScreen.SIMPLE -> SimpleDemoScreen(onView = { uri ->
                                    viewerUri = uri
                                    currentScreen = DemoScreen.VIEWER
                                })
                                DemoScreen.STREAM -> StreamDemoScreen()
                                DemoScreen.RESIZING -> ResizingDemoScreen()
                                DemoScreen.PANORAMA -> PanoramaDemoScreen()
                                DemoScreen.QR_CODE -> QrCodeDemoScreen()
                                DemoScreen.VIEWER -> ViewerDemoScreen(
                                    initialUri = viewerUri,
                                    onEditable = { editableUri = it },
                                )
                                DemoScreen.EDITOR -> viewerUri?.let { picture ->
                                    EditorDemoScreen(
                                        uri = picture,
                                        // The copy shows in the viewer in place of the picture.
                                        onSaved = { saved ->
                                            viewerUri = saved
                                            currentScreen = DemoScreen.VIEWER
                                        },
                                        onClose = { currentScreen = DemoScreen.VIEWER },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * What to tell the user about a picture that failed, and what they can do about it, or null when
 * there is nothing to tell: a cancelled capture was called off by the user (rejecting it, or
 * taking another) or by the screen going away, so it is no news to them.
 */
private fun describe(error: CameraError): String? = when (error) {
    is CameraError.UnsupportedFeature -> "This camera can't do that"
    is CameraError.StorageFull -> "Storage is full"
    is CameraError.CameraDisconnected -> "The camera disconnected"
    is CameraError.PermissionDenied -> "Needs ${error.permission.substringAfterLast('.')}"
    is CameraError.CameraBusy -> "Another app is using the camera"
    is CameraError.Cancelled -> null
    is CameraError.Unknown -> "Capture failed"
}

/** The frame rate a slow-motion recording plays back at, which makes its rate a speed. */
private const val SLOW_MOTION_PLAYBACK_FRAME_RATE = 30

/** The gains the gain button steps through, in dB. */
private val GAINS = listOf(0f, 6f, 12f, -12f, -6f)

/** The gain after this one, back to 0 after the last. */
private fun nextGain(gain: Float): Float = GAINS[(GAINS.indexOf(gain) + 1) % GAINS.size]

/** The quietest level the meter shows; anything below reads as empty. */
private const val METER_FLOOR_DBFS = -60f

/** A level meter for the sound being recorded: a bar for the RMS and a tick for the peak. */
@Composable
private fun LevelMeter(peakDbfs: Float, rmsDbfs: Float, modifier: Modifier = Modifier) {
    fun fraction(dbfs: Float) =
        if (dbfs.isInfinite() || dbfs <= METER_FLOOR_DBFS) 0f
        else ((dbfs - METER_FLOOR_DBFS) / -METER_FLOOR_DBFS).coerceAtMost(1f)
    Canvas(modifier.size(width = 160.dp, height = 8.dp)) {
        drawRoundRect(Color(0x66000000), cornerRadius = CornerRadius(size.height / 2))
        drawRoundRect(if (peakDbfs >= -3f) Color(0xFFFF5252) else Color(0xFF69F0AE),
            size = Size(size.width * fraction(rmsDbfs), size.height),
            cornerRadius = CornerRadius(size.height / 2))
        val peak = size.width * fraction(peakDbfs)
        drawRect(Color.White, topLeft = Offset((peak - 3.dp.toPx()).coerceAtLeast(0f), 0f),
            size = Size(3.dp.toPx(), size.height))
    }
}

@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
@Composable
fun SimpleDemoScreen(onView: (Uri) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Hoisted and saved, so the lens, zoom, picture format and motion photo survive a rotation.
    val settings = rememberCameraSettings {
        // A swipe up or down, or two taps, switches cameras, as in Samsung's camera and Instagram.
        gestures = setOf(Gesture.SWIPE_VERTICAL, Gesture.DOUBLE_TAP)
        // Zebras from 90% of white, a little before clipping, to leave room to pull back.
        zebraThreshold = 0.9f
    }
    // The view's theme doesn't know this app's Material colours, so the zebras get them here.
    val zebraColor = MaterialTheme.colorScheme.primary
    LaunchedEffect(zebraColor) { settings.zebraColor = zebraColor }
    val cameraController = rememberCameraController()
    val cameraState = cameraController.state
    // The mode picked in the row; while none is, the HDR switch's mode applies.
    var pickedPhotoMode by rememberSaveable { mutableStateOf(PhotoMode.NONE) }
    // A DNG beside each JPEG, where the camera can write one.
    val rawSupported = cameraState?.supportedPictureFormats?.contains(PictureFormat.RAW_JPEG) == true
    // HDR, as in the Java sample: captures in HDR, which on this screen, which records no video,
    // means Ultra HDR pictures, through the HDR photo mode, which runs through the phone maker's
    // HDR where it has one. The preview follows on its own where the display shows HDR.
    var hdr by rememberSaveable { mutableStateOf(false) }
    val ultraHdrSupported =
        cameraState?.supportedPictureFormats?.contains(PictureFormat.ULTRA_HDR) == true
    val supportedPhotoModes = cameraState?.supportedPhotoModes.orEmpty()
    val hdrSupported = ultraHdrSupported || PhotoMode.HDR in supportedPhotoModes
    val photoMode = when {
        pickedPhotoMode in supportedPhotoModes -> pickedPhotoMode
        hdr && PhotoMode.HDR in supportedPhotoModes -> PhotoMode.HDR
        else -> PhotoMode.NONE
    }
    // The settings take the mode once a camera is open and can say which it has, so a mode
    // brought back after a rotation is not dropped before then.
    LaunchedEffect(cameraState?.supportedPhotoModes, photoMode) {
        if (cameraState?.supportedPhotoModes != null) {
            settings.photoMode = photoMode
        }
    }
    // HEIF pictures, about half a JPEG's size, where the device can encode them.
    val heifSupported = cameraState?.supportedPictureFormats?.contains(PictureFormat.HEIF) == true
    // Pictures with the moments around the shutter, where the camera can take them.
    val motionPhotoSupported = cameraState?.isMotionPhotoSupported == true
    // Flat log video for grading, where the camera can record it, and the LUT that grades it.
    val logSupported = cameraState?.supportedDynamicRanges?.contains(DynamicRange.LOG) == true
    // The frame rates the next recording can be taken at for slow motion, where the camera can.
    val slowMotionFrameRates = cameraState?.supportedSlowMotionFrameRates.orEmpty()
    // A lens that cannot keep the rate records at normal speed. Asked only once a camera is open,
    // so a rate brought back after a rotation is not dropped before the camera can say.
    LaunchedEffect(cameraState?.supportedSlowMotionFrameRates) {
        val rates = cameraState?.supportedSlowMotionFrameRates ?: return@LaunchedEffect
        if (settings.slowMotionFrameRate !in rates) {
            settings.slowMotionFrameRate = 0
        }
    }
    val slowMotion = settings.slowMotionFrameRate
    val recording = cameraState?.isRecording == true
    val recordingPaused = cameraState?.isRecordingPaused == true
    // Pausing keeps one file going, as Samsung's and Pixel's camera apps do.
    val canPauseRecording = recording && cameraState?.isRecordingPauseSupported == true
    // The level of the sound being recorded, drawn as a meter: peak and RMS in dBFS.
    var audioLevel by remember { mutableStateOf(Pair(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)) }
    LaunchedEffect(recording) {
        if (!recording) {
            audioLevel = Pair(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        }
    }
    val audioInputs = cameraState?.audioInputs.orEmpty()
    // The stabilization modes this lens has to pick from, beyond off.
    val stabilizationModes = cameraState?.supportedStabilizationModes.orEmpty().sorted()
    // No noise reduction or sharpening, for a picture to edit later, where the lens can turn
    // either off. Saved apart from the levels, which follow it as far as each lens can.
    var natural by rememberSaveable { mutableStateOf(false) }
    val noiseReductions = cameraState?.supportedNoiseReductions
    val sharpenings = cameraState?.supportedSharpenings
    val naturalSupported = ProcessingLevel.OFF in noiseReductions.orEmpty()
            || ProcessingLevel.OFF in sharpenings.orEmpty()
    LaunchedEffect(natural, noiseReductions, sharpenings) {
        if (noiseReductions == null || sharpenings == null) return@LaunchedEffect
        settings.noiseReduction = if (natural && ProcessingLevel.OFF in noiseReductions)
            ProcessingLevel.OFF else ProcessingLevel.AUTO
        settings.sharpening = if (natural && ProcessingLevel.OFF in sharpenings)
            ProcessingLevel.OFF else ProcessingLevel.AUTO
    }
    // The exposure tool showing: the histogram or waveform drawn here from the camera's numbers,
    // or the camera's own zebras or false colour, which the settings turn on.
    var scopeMode by rememberSaveable { mutableStateOf(ScopeMode.OFF) }
    var histogram by remember { mutableStateOf<Histogram?>(null) }
    var waveform by remember { mutableStateOf<Waveform?>(null) }
    LaunchedEffect(scopeMode) {
        settings.zebraEnabled = scopeMode == ScopeMode.ZEBRAS
        settings.falseColorEnabled = scopeMode == ScopeMode.FALSE_COLOR
        histogram = null
        waveform = null
    }
    // The sample's face mask, where MediaPipe runs and the camera can draw on its frames.
    val faceMaskSupported = FaceMasks.isAvailable() && cameraState?.isFrameEffectSupported == true
    var faceMaskOn by remember { mutableStateOf(false) }
    // The physical lenses behind this camera, widest first, where it has a choice.
    val lenses = cameraState?.lenses.orEmpty()
    // The last picture filed; with RAW on, the DNG, which is filed after the JPEG.
    var lastSaved by remember { mutableStateOf<Uri?>(null) }
    var hasRequiredPermissions by remember { mutableStateOf(false) }
    var uiStatusText by remember { mutableStateOf("") }

    val allPermissions = remember { (Permissions.REQUIRED_PERMISSIONS + Permissions.OPTIONAL_PERMISSIONS).distinct().toTypedArray() }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsMap ->
        hasRequiredPermissions = Permissions.REQUIRED_PERMISSIONS.all { permissionsMap[it] == true }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(allPermissions) }

    // A burst runs for as long as its button is held, into a directory of the app's own: the
    // pictures are kept for the app to work with rather than filed in the gallery.
    val burstDirectory = remember { File(context.cacheDir, "burst") }
    val burstInteractions = remember { MutableInteractionSource() }
    val burstPressed by burstInteractions.collectIsPressedAsState()
    LaunchedEffect(burstPressed) {
        val controller = cameraController
        if (!burstPressed) {
            controller.stopBurst()
            return@LaunchedEffect
        }
        burstDirectory.listFiles()?.forEach { it.delete() }
        var taken = 0
        controller.startBurst(
            burstDirectory,
            MAX_BURST_PICTURES,
            onImageCaptured = { uiStatusText = "Burst: ${++taken}" },
            onFinished = { count -> uiStatusText = "Burst took $count pictures" }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (uiStatusText.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = uiStatusText,
                    modifier = Modifier.padding(16.dp).align(Alignment.CenterHorizontally),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, color = Color.White)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
        }

        if (hasRequiredPermissions) {
            // The volume keys take pictures here, as in a phone's camera app, and held they
            // record. Keys reach whatever holds the focus, so the camera takes it.
            val cameraFocus = remember { FocusRequester() }
            LaunchedEffect(cameraController) {
                cameraController.setVolumeKeysEnabled(true)
                cameraFocus.requestFocus()
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .focusRequester(cameraFocus)
                    .onKeyEvent { cameraController.dispatchKeyEvent(it.nativeKeyEvent) }
                    .focusable()
            ) {
                Camera(
                    settings = settings,
                    controller = cameraController,
                    modifier = Modifier.fillMaxSize(),
                    onGesture = { cameraController.toggleCamera() },
                    onImageConfirmation = { uiStatusText = "Confirm Image?" },
                    // The shutter button reports its own pictures; this also hears the ones the
                    // volume keys take, so the viewer opens the newest either way.
                    onImageSaved = { uri -> lastSaved = uri },
                    onVideoSaved = { uri ->
                        uiStatusText = "Saved: $uri"
                        if (settings.dynamicRange == DynamicRange.LOG) {
                            // The LUT goes to the editor with the footage.
                            scope.launch {
                                cameraController.getLogLut()?.let { lut ->
                                    uiStatusText = "Saved: $uri\nGrade with $lut"
                                }
                            }
                        }
                    },
                    onVideoCaptureFailed = { uiStatusText = "Recording Failed" },
                    onAudioLevel = { peak, rms -> audioLevel = Pair(peak, rms) },
                    onHistogram = if (scopeMode == ScopeMode.HISTOGRAM) ({ histogram = it }) else null,
                    onWaveform = if (scopeMode == ScopeMode.WAVEFORM) ({ waveform = it }) else null,
                )
                if (recording) {
                    LevelMeter(audioLevel.first, audioLevel.second,
                        Modifier.align(Alignment.BottomCenter).padding(12.dp))
                }
                val scopeModifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .size(width = 160.dp, height = 96.dp)
                when (scopeMode) {
                    ScopeMode.HISTOGRAM -> HistogramScope(histogram, scopeModifier)
                    ScopeMode.WAVEFORM -> WaveformScope(waveform, scopeModifier)
                    else -> {}
                }

                PhotoModeToggles(
                    supported = supportedPhotoModes,
                    selected = pickedPhotoMode,
                    onSelected = { pickedPhotoMode = it },
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Button(
                    onClick = { cameraController.toggleCamera() },
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                ) {
                    Icon(Icons.Default.Cameraswitch, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Toggle Camera", fontWeight = FontWeight.SemiBold)
                }

                // Held rather than tapped, so it reports presses instead of clicks.
                FilledTonalIconButton(
                    onClick = {},
                    enabled = cameraState != null,
                    interactionSource = burstInteractions
                ) {
                    Icon(Icons.Default.BurstMode, contentDescription = "Burst")
                }

                FilledTonalIconButton(
                    onClick = {
                        if (recording) cameraController.stopRecording() else cameraController.startRecording()
                    },
                    enabled = cameraState != null
                ) {
                    Icon(
                        if (recording) Icons.Default.Stop else Icons.Default.Videocam,
                        contentDescription = if (recording) "Stop recording" else "Record"
                    )
                }

                if (canPauseRecording) {
                    FilledTonalIconButton(
                        onClick = {
                            if (recordingPaused) cameraController.resumeRecording() else cameraController.pauseRecording()
                        }
                    ) {
                        Icon(
                            if (recordingPaused) Icons.Default.FiberManualRecord else Icons.Default.Pause,
                            contentDescription = if (recordingPaused) "Resume recording" else "Pause recording"
                        )
                    }
                }

                Button(
                    onClick = {
                        uiStatusText = "Capturing..."
                        scope.launch {
                            when (val result = cameraController.capturePicture()) {
                                is CaptureResult.Success -> {
                                    uiStatusText = "Saved: ${result.uri}"
                                    lastSaved = result.uris.last()
                                    Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
                                }
                                // An empty status hides the status line, which clears
                                // "Capturing..." when there is nothing to report.
                                is CaptureResult.Failure ->
                                    uiStatusText = describe(result.error) ?: ""
                            }
                        }
                    },
                    enabled = cameraState != null,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Take Picture", fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // The picture formats, each turning the others off, and log video, on a row of their own
            // so the controls below keep their room.
            if (rawSupported || hdrSupported || heifSupported || logSupported) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (rawSupported) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = settings.pictureFormat == PictureFormat.RAW_JPEG,
                                onCheckedChange = {
                                    settings.pictureFormat =
                                        if (it) PictureFormat.RAW_JPEG else PictureFormat.JPEG
                                    // A DNG and an HDR picture are two different files.
                                    if (it) hdr = false
                                })
                            Text("RAW", color = Color.White)
                        }
                    }
                    if (hdrSupported) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = hdr,
                                onCheckedChange = {
                                    hdr = it
                                    settings.pictureFormat = if (it && ultraHdrSupported) {
                                        PictureFormat.ULTRA_HDR
                                    } else {
                                        PictureFormat.JPEG
                                    }
                                })
                            Text("HDR", color = Color.White)
                        }
                    }
                    if (heifSupported) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = settings.pictureFormat == PictureFormat.HEIF,
                                onCheckedChange = {
                                    settings.pictureFormat =
                                        if (it) PictureFormat.HEIF else PictureFormat.JPEG
                                    if (it) hdr = false
                                })
                            Text("HEIF", color = Color.White)
                        }
                    }
                    if (logSupported) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = settings.dynamicRange == DynamicRange.LOG,
                                onCheckedChange = {
                                    settings.dynamicRange = if (it) DynamicRange.LOG else DynamicRange.SDR
                                })
                            Text("Log", color = Color.White)
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // One button for the speed of the next recording: up through the time-lapse
                // speeds, then down through the slow-motion rates this lens has, then back to
                // normal. It is read when a recording starts, so it is fixed while one is under way.
                TextButton(
                    onClick = {
                        if (slowMotion != 0) {
                            val next = slowMotionFrameRates.indexOf(slowMotion) + 1
                            settings.slowMotionFrameRate = slowMotionFrameRates.getOrElse(next) { 0 }
                        } else {
                            val next = TIME_LAPSE_SPEEDS.firstOrNull { it > settings.timeLapseSpeed }
                            settings.timeLapseSpeed = next ?: TIME_LAPSE_SPEEDS[0]
                            if (next == null) {
                                settings.slowMotionFrameRate = slowMotionFrameRates.firstOrNull() ?: 0
                            }
                        }
                    },
                    enabled = !recording
                ) {
                    Icon(
                        if (slowMotion != 0) Icons.Default.SlowMotionVideo else Icons.Default.Timelapse,
                        contentDescription = "Recording speed",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        if (slowMotion != 0) "1/${slowMotion / SLOW_MOTION_PLAYBACK_FRAME_RATE}x" else "${settings.timeLapseSpeed}x",
                        fontWeight = FontWeight.SemiBold
                    )
                }
                TextButton(onClick = { scopeMode = scopeMode.next() }) {
                    Icon(Icons.Default.Exposure, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(scopeMode.label, fontWeight = FontWeight.SemiBold)
                }
                if (faceMaskSupported) {
                    IconToggleButton(
                        checked = faceMaskOn,
                        onCheckedChange = { on ->
                            faceMaskOn = on
                            if (!on) {
                                cameraController.applyFaceMask(null)
                                return@IconToggleButton
                            }
                            uiStatusText = "Loading the face mask"
                            scope.launch {
                                // The model is downloaded the first time, then kept.
                                val mask = try {
                                    FaceMasks.load(context)
                                } catch (e: IOException) {
                                    null
                                }
                                if (!faceMaskOn) return@launch
                                val applied = mask != null && cameraController.state != null &&
                                    cameraController.applyFaceMask(mask)
                                faceMaskOn = applied
                                uiStatusText = if (applied) "" else "The face mask is unavailable"
                            }
                        }) {
                        Icon(
                            Icons.Default.Face,
                            contentDescription = "Face mask",
                            tint = if (faceMaskOn) MaterialTheme.colorScheme.primary else Color.White
                        )
                    }
                }
                if (motionPhotoSupported) {
                    IconToggleButton(
                        checked = settings.motionPhotoEnabled,
                        onCheckedChange = { settings.motionPhotoEnabled = it }) {
                        Icon(
                            if (settings.motionPhotoEnabled) Icons.Default.MotionPhotosOn else Icons.Default.MotionPhotosOff,
                            contentDescription = "Motion photo",
                            tint = Color.White
                        )
                    }
                }
                Button(
                    onClick = { lastSaved?.let(onView) },
                    enabled = lastSaved != null,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("View", fontWeight = FontWeight.SemiBold)
                }
            }

            // Three pictures two stops apart, filed in the gallery, for an HDR merge. The metered
            // one is the one View opens.
            var bracketing by remember { mutableStateOf(false) }
            TextButton(
                onClick = {
                    bracketing = true
                    cameraController.takeBracket(
                        Bracket.exposure(-2f, 0f, 2f),
                        onImageSaved = { uri, step ->
                            if (abs(step) < 0.1f || lastSaved == null) lastSaved = uri
                        },
                        onFinished = { count ->
                            bracketing = false
                            Toast.makeText(context, "Bracketed $count pictures", Toast.LENGTH_SHORT)
                                .show()
                        }
                    )
                },
                enabled = cameraState != null && !bracketing,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Text("±2 EV", fontWeight = FontWeight.SemiBold)
            }

            // The recording's sound: mute, wind reduction, gain and the input.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconToggleButton(
                    checked = settings.audioMuted,
                    onCheckedChange = { settings.audioMuted = it }) {
                    Icon(
                        if (settings.audioMuted) Icons.Default.MicOff else Icons.Default.Mic,
                        contentDescription = "Mute",
                        tint = Color.White
                    )
                }
                if (cameraState?.isWindNoiseReductionSupported == true) {
                    IconToggleButton(
                        checked = settings.windNoiseReductionEnabled,
                        onCheckedChange = { settings.windNoiseReductionEnabled = it }) {
                        Icon(Icons.Default.Air, contentDescription = "Wind cut",
                            tint = if (settings.windNoiseReductionEnabled) Color.White else Color.Gray)
                    }
                }
                IconToggleButton(
                    checked = settings.voice == CameraView.VOICE_ROBOT,
                    onCheckedChange = {
                        settings.voice = if (it) CameraView.VOICE_ROBOT else CameraView.VOICE_NONE
                    }) {
                    Icon(Icons.Default.SmartToy, contentDescription = "Robot voice",
                        tint = if (settings.voice == CameraView.VOICE_ROBOT) Color.White else Color.Gray)
                }
                TextButton(onClick = { settings.audioGain = nextGain(settings.audioGain) }) {
                    Text("%+d dB".format(settings.audioGain.toInt()), fontWeight = FontWeight.SemiBold)
                }
                if (audioInputs.size > 1) {
                    TextButton(onClick = {
                        val next = audioInputs.indexOf(settings.audioInput) + 1
                        settings.audioInput = audioInputs.getOrNull(next)
                    }) {
                        Text(settings.audioInput?.productName?.toString() ?: "Camera mic",
                            fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (stabilizationModes.size > 1 || naturalSupported) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (stabilizationModes.size > 1) {
                        // Steps through this lens's modes. The mode picked carries to the other
                        // lens, which applies the best it has where it lacks it.
                        val mode = settings.stabilizationMode ?: StabilizationMode.OFF
                        TextButton(onClick = {
                            val next = stabilizationModes.indexOf(mode) + 1
                            settings.stabilizationMode =
                                stabilizationModes.getOrElse(next) { stabilizationModes.first() }
                        }) {
                            Text(
                                "Steady: ${mode.name.lowercase()}",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    if (naturalSupported) {
                        // The label toggles it too, as one control.
                        Row(
                            modifier = Modifier.toggleable(
                                value = natural,
                                onValueChange = { natural = it },
                                role = Role.Checkbox
                            ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = natural, onCheckedChange = null)
                            Text("Natural", color = Color.White)
                        }
                    }
                }
            }

            // The next recording's format, on a row of its own so the controls above keep their room.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // The next recording's frame rate, codec, bit rate and timecode, in a menu.
                Box {
                    var videoFormatOpen by remember { mutableStateOf(false) }
                    TextButton(onClick = { videoFormatOpen = true }, enabled = !recording) {
                        Text(
                            if (settings.videoFrameRate == 0) "Auto fps" else "${settings.videoFrameRate} fps",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    DropdownMenu(expanded = videoFormatOpen, onDismissRequest = { videoFormatOpen = false }) {
                        (listOf(0) + cameraState?.supportedVideoFrameRates.orEmpty()).forEach { rate ->
                            DropdownMenuItem(
                                text = { Text(if (rate == 0) "Auto fps" else "$rate fps") },
                                onClick = { settings.videoFrameRate = rate; videoFormatOpen = false },
                                trailingIcon = { if (settings.videoFrameRate == rate) Icon(Icons.Default.Check, null) })
                        }
                        cameraState?.supportedVideoCodecs.orEmpty().forEach { codec ->
                            DropdownMenuItem(
                                text = { Text(if (codec == VideoCodec.AUTO) "Codec: auto" else "Codec: ${codec.name}") },
                                onClick = { settings.videoCodec = codec; videoFormatOpen = false },
                                trailingIcon = { if (settings.videoCodec == codec) Icon(Icons.Default.Check, null) })
                        }
                        listOf(0, 10, 20, 50).forEach { megabits ->
                            DropdownMenuItem(
                                text = { Text(if (megabits == 0) "Bit rate: auto" else "Bit rate: $megabits Mbps") },
                                onClick = { settings.videoBitRate = megabits * 1_000_000; videoFormatOpen = false },
                                trailingIcon = { if (settings.videoBitRate == megabits * 1_000_000) Icon(Icons.Default.Check, null) })
                        }
                        DropdownMenuItem(
                            text = { Text("Timecode") },
                            onClick = { settings.timecodeEnabled = !settings.timecodeEnabled; videoFormatOpen = false },
                            trailingIcon = { if (settings.timecodeEnabled) Icon(Icons.Default.Check, null) })
                    }
                }
            }

            // The shape of pictures and recordings, on a row of its own so the controls above
            // keep their room. A tap steps it.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = {
                    val ratios = AspectRatio.entries
                    settings.aspectRatio = ratios[(settings.aspectRatio.ordinal + 1) % ratios.size]
                }) {
                    Text(
                        when (settings.aspectRatio) {
                            AspectRatio.AUTO -> "Auto"
                            AspectRatio.VIEW -> "View"
                            AspectRatio.RATIO_4_3 -> "4:3"
                            AspectRatio.RATIO_16_9 -> "16:9"
                            AspectRatio.RATIO_1_1 -> "1:1"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (lenses.isNotEmpty()) {
                // Auto, then each lens from the widest, then auto again. A lens of the other
                // camera is kept for when it is back, and shown as auto meanwhile.
                val lens = settings.lens?.takeIf { it in lenses }
                TextButton(
                    onClick = {
                        val index = lens?.let { lenses.indexOf(it) } ?: -1
                        settings.lens = lenses.getOrNull(index + 1)
                    },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        when {
                            lens == null -> "Lens: auto"
                            lens.equivalentFocalLength > 0 -> "Lens: ${lens.equivalentFocalLength} mm"
                            else -> "Lens: %.1fx".format(lens.zoomRatio)
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        } else {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Button(onClick = { permissionLauncher.launch(allPermissions) }) {
                    Text("Request Permission")
                }
            }
        }
    }
}

/**
 * An icon for each photo mode the camera has, but HDR, which is part of the HDR switch. Tapping
 * one turns its mode on, and tapping it again turns it off; the one that is on takes the theme's
 * primary colour.
 */
@Composable
fun PhotoModeToggles(
    supported: Set<PhotoMode>,
    selected: PhotoMode,
    onSelected: (PhotoMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(modifier = modifier) {
        PhotoMode.entries.filter {
            it != PhotoMode.NONE && it != PhotoMode.HDR && it in supported
        }.forEach { mode ->
            IconToggleButton(
                checked = mode == selected,
                onCheckedChange = { checked -> onSelected(if (checked) mode else PhotoMode.NONE) }
            ) {
                Icon(
                    imageVector = mode.icon(),
                    contentDescription = mode.name,
                    tint = if (mode == selected) MaterialTheme.colorScheme.primary else Color.White
                )
            }
        }
    }
}

/** The icon for a photo mode's button. */
private fun PhotoMode.icon(): ImageVector = when (this) {
    PhotoMode.BACKGROUND_BLUR -> Icons.Default.BlurOn
    PhotoMode.NIGHT -> Icons.Default.Nightlight
    PhotoMode.FACE_RETOUCH -> Icons.Default.FaceRetouchingNatural
    PhotoMode.AUTO, PhotoMode.HDR, PhotoMode.NONE -> Icons.Default.AutoAwesome
}

@RequiresPermission(allOf = [Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO])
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
        if (hasRequiredPermissions) {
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

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun ResizingDemoScreen() {
    val cameraController = rememberCameraController()
    var isResized by remember { mutableStateOf(false) }
    var hasRequiredPermissions by remember { mutableStateOf(false) }

    val allPermissions = remember { (Permissions.REQUIRED_PERMISSIONS + Permissions.OPTIONAL_PERMISSIONS).distinct().toTypedArray() }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsMap ->
        hasRequiredPermissions = Permissions.REQUIRED_PERMISSIONS.all { permissionsMap[it] == true }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(allPermissions) }

    val boxPadding by animateDpAsState(targetValue = if (isResized) 16.dp else 0.dp, animationSpec = tween(400), label = "padding")
    val boxWidth by animateDpAsState(targetValue = if (isResized) 180.dp else 360.dp, animationSpec = tween(400), label = "width")
    val boxHeight by animateDpAsState(targetValue = if (isResized) 120.dp else 500.dp, animationSpec = tween(400), label = "height")
    val horizontalBias by animateFloatAsState(targetValue = if (isResized) 1f else 0f, animationSpec = tween(400), label = "hBias")
    val verticalBias by animateFloatAsState(targetValue = if (isResized) 1f else -1f, animationSpec = tween(400), label = "vBias")
    val cornerRadius by animateDpAsState(targetValue = if (isResized) 12.dp else 24.dp, animationSpec = tween(400), label = "cornerRadius")

    Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        if (hasRequiredPermissions) {
            Box(
                modifier = Modifier
                    .size(width = boxWidth, height = boxHeight)
                    .align(androidx.compose.ui.BiasAlignment(horizontalBias, verticalBias))
                    .padding(boxPadding)
                    .clip(RoundedCornerShape(cornerRadius))
            ) {
                Camera(
                    controller = cameraController,
                    modifier = Modifier.fillMaxSize()
                )
            }

            Button(
                onClick = { isResized = !isResized },
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF757575))
            ) {
                Text("Resize")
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

/**
 * Sweeps a panorama or a photosphere. The camera draws the guide over its own preview, so this is
 * only the controls and the result.
 */
@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun PanoramaDemoScreen() {
    val cameraController = rememberCameraController()
    val cameraState = cameraController.state
    var hasRequiredPermissions by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(PanoramaMode.PANORAMA) }
    var status by remember { mutableStateOf("Turn on the spot; for a photosphere, hold the circle on each dot") }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsMap ->
        hasRequiredPermissions = Permissions.REQUIRED_PERMISSIONS.all { permissionsMap[it] == true }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(Permissions.REQUIRED_PERMISSIONS) }

    val sweeping = cameraState?.isCapturingPanorama == true
    // Aiming straight up lays the phone face down, which turns the screen off on a phone that
    // watches for it, and with it the camera.
    val view = LocalView.current
    DisposableEffect(sweeping) {
        view.keepScreenOn = sweeping
        onDispose { view.keepScreenOn = false }
    }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = status,
                modifier = Modifier.padding(16.dp).align(Alignment.CenterHorizontally),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, color = Color.White)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (hasRequiredPermissions) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(24.dp))) {
                Camera(
                    controller = cameraController,
                    modifier = Modifier.fillMaxSize()
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                Button(
                    onClick = {
                        mode = if (mode == PanoramaMode.PANORAMA) PanoramaMode.PHOTOSPHERE else PanoramaMode.PANORAMA
                    },
                    enabled = !sweeping,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                ) {
                    Text(if (mode == PanoramaMode.PANORAMA) "Panorama" else "Photosphere", fontWeight = FontWeight.SemiBold)
                }

                Button(
                    onClick = {
                        val controller = cameraController
                        if (sweeping) {
                            controller.stopPanorama()
                            return@Button
                        }
                        val started = controller.startPanorama(
                            mode,
                            onProgress = { status = "${Math.round(it * 100)}% covered" },
                            onSaved = { uri -> status = "Saved to $uri" },
                            onFailed = { status = "Nothing was captured" })
                        if (!started) {
                            status = "This device cannot report which way it is pointing"
                        }
                    },
                    enabled = cameraState != null,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    Icon(Icons.Default.Panorama, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (sweeping) "Done" else "Start", fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            Button(onClick = { permissionLauncher.launch(Permissions.REQUIRED_PERMISSIONS) }) {
                Text("Request Permission")
            }
        }
    }
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
fun QrCodeDemoScreen() {
    val context = LocalContext.current
    val cameraController = rememberCameraController()
    // Scans while this screen is shown and the camera is open, entering the scanner again each
    // time the camera reopens.
    val barcodes = remember(cameraController) {
        cameraController.barcodes(Barcode.Format.ALL_FORMATS)
    }
    val detectedBarcodes by barcodes.collectAsStateWithLifecycle(initialValue = emptyList())
    var hasRequiredPermissions by remember { mutableStateOf(false) }

    val allPermissions = remember { (Permissions.REQUIRED_PERMISSIONS + Permissions.OPTIONAL_PERMISSIONS).distinct().toTypedArray() }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsMap ->
        hasRequiredPermissions = Permissions.REQUIRED_PERMISSIONS.all { permissionsMap[it] == true }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(allPermissions) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Barcodes detected: ${detectedBarcodes.size}",
                modifier = Modifier.padding(16.dp).align(Alignment.CenterHorizontally),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, color = Color.White)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (hasRequiredPermissions) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(24.dp))) {
                Camera(
                    controller = cameraController,
                    modifier = Modifier.fillMaxSize()
                )

                if (detectedBarcodes.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(16.dp)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        detectedBarcodes.forEach { barcode ->
                            val url = barcode.url
                            val wifi = barcode.wifi
                            val phone = barcode.phone
                            val email = barcode.email
                            val sms = barcode.sms
                            val geo = barcode.geoPoint
                            val text = barcode.displayValue ?: barcode.rawValue

                            val (title, action) = when {
                                url != null && url.url != null -> "Open URL: ${url.url}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.url))) } catch (_: Exception) {}
                                }
                                wifi != null && wifi.ssid != null -> "Connect Wi-Fi: ${wifi.ssid}" to {
                                    // The system's own panel saves the network, filled in.
                                    try { wifi.createJoinIntent()?.let { context.startActivity(it) } } catch (_: Exception) {}
                                }
                                phone != null && phone.number != null -> "Call: ${phone.number}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${phone.number}"))) } catch (_: Exception) {}
                                }
                                email != null && email.address != null -> "Email: ${email.address}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${email.address}"))) } catch (_: Exception) {}
                                }
                                sms != null && sms.phoneNumber != null -> "SMS: ${sms.phoneNumber}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${sms.phoneNumber}"))) } catch (_: Exception) {}
                                }
                                geo != null -> "Location: ${geo.lat}, ${geo.lng}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${geo.lat},${geo.lng}"))) } catch (_: Exception) {}
                                }
                                text != null -> "Search: $text" to {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(text)}"))) } catch (_: Exception) {}
                                }
                                else -> "Barcode detected" to {}
                            }

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { action() },
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                                shape = RoundedCornerShape(16.dp),
                                elevation = CardDefaults.cardElevation(6.dp)
                            ) {
                                Text(
                                    text = title,
                                    modifier = Modifier.padding(16.dp),
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Button(onClick = { permissionLauncher.launch(allPermissions) }) {
                Text("Request Permission")
            }
        }
    }
}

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
                Text(status, color = Color.White, modifier = Modifier.align(Alignment.Center).padding(24.dp))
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
                Text("Gyro", color = Color.White)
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
