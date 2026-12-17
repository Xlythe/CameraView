package com.xlythe.sample.multiplatform

import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraControls
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.Media
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.Recording
import com.xlythe.camera.compose.RecordingOptions
import com.xlythe.camera.compose.TestCameras
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.launch

/**
 * The app: the camera full screen, with a grid over it, its state shown as an icon where there's
 * something to say, a picker for the cameras the system has, a shutter and a record button, the
 * last capture to look at again, and a settings sheet drawn from what the camera can do.
 *
 * It asks for the camera once as it starts, as a camera app does; the library never asks by
 * itself. Then it opens the camera the user picked, or its own choice, and the session's state
 * says the rest. Tap the viewfinder to focus and pinch it to zoom, where the camera can.
 *
 * With [testCameras], it runs on the library's test cameras instead of the device's, as each
 * launcher does when asked to: on a simulator or a computer with no camera, and in tests.
 */
@Composable
fun CameraApp(testCameras: Boolean = false) {
    if (testCameras) TestCameras { CameraScreen() } else CameraScreen()
}

/** The screen, on whichever cameras the session opens. */
@Composable
private fun CameraScreen() {
    val session = rememberCameraSession()
    val state by session.state.collectAsState()
    val cameras by session.cameras.collectAsState()
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<CameraId?>(null) }
    var asked by remember { mutableStateOf(false) }
    var permission by remember { mutableStateOf<PermissionStatus?>(null) }
    var grid by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var withSound by remember { mutableStateOf(true) }
    var remote by remember { mutableStateOf(false) }
    var last by remember { mutableStateOf<Media?>(null) }
    var reviewing by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    val controls by session.controls.collectAsState()
    val camera = cameras.firstOrNull { it.id == picked } ?: preferred(cameras)
    val capabilities = (state as? CameraSessionState.Open)?.capabilities
    // Runs a capture or a change, leaving things as they were where the camera refuses it.
    val run: (suspend () -> Unit) -> Unit = { block -> scope.launch { attempt(block) } }

    // Each capture replaces the last, which lets its file go.
    fun keep(media: Media) {
        last?.close()
        last = media
    }
    DisposableEffect(Unit) { onDispose { last?.close() } }

    LaunchedEffect(session) {
        permission = session.requestPermission(Permission.CAMERA)
        asked = true
    }
    // Opens the camera as it changes: picked, or the app's choice as cameras come and go.
    LaunchedEffect(asked, camera?.id) {
        if (asked && camera != null) session.open(camera.id)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // The viewfinder takes taps, pinches, the wheel, keys and a screen reader's adjust and
        // activate by itself; the app names it for screen readers.
        Viewfinder(session, Modifier.fillMaxSize().semantics { contentDescription = "Viewfinder" }) {
            if (grid) ThirdsGrid()
        }
        if (remote) {
            RemotePreview(
                session,
                Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 16.dp),
            )
        }
        StatusBarScrim()
        StateOverlay(
            state = state,
            permission = permission,
            noCamera = asked && camera == null,
            onRetry = {
                scope.launch {
                    // Shows the system's prompt only where it still can; otherwise this reads the
                    // permission as it stands, after a trip to the settings, say.
                    permission = session.requestPermission(Permission.CAMERA)
                    camera?.let { session.open(it.id) }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Controls(
            cameras = cameras,
            selected = camera,
            onPick = { picked = it },
            grid = grid,
            onGrid = { grid = !grid },
            onSettings = { settingsOpen = !settingsOpen },
            captureBar = {
                CaptureBar(
                    last = last,
                    canTakePicture = capabilities?.photo is Capability.Supported,
                    canRecord = capabilities?.video is Capability.Supported,
                    isRecording = recording != null,
                    onReview = { reviewing = true },
                    onShutter = { run { keep(session.takePicture(MediaDestination.Temporary)) } },
                    onRecord = {
                        val running = recording
                        if (running != null) {
                            recording = null
                            run { keep(running.stop()) }
                        } else {
                            val sound = withSound && capabilities?.audio is Capability.Supported
                            run {
                                recording = session.startRecording(
                                    MediaDestination.Temporary, RecordingOptions(audio = sound))
                            }
                        }
                    },
                )
            },
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        )
        if (settingsOpen) {
            // Tapping outside the sheet closes it, as a bottom sheet does.
            Box(
                Modifier.fillMaxSize()
                    .semantics { contentDescription = "Close the settings" }
                    .clickable(MutableInteractionSource(), indication = null) { settingsOpen = false },
            )
        }
        AnimatedVisibility(
            settingsOpen,
            Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically { it },
            exit = slideOutVertically { it },
        ) {
            SettingsSheet(
                capabilities = capabilities,
                // Any open camera streams its frames, as any open camera takes pictures.
                settings = settingsOf(session, capabilities, controls, withSound, run) { withSound = it } +
                    Setting("Remote preview", capabilities?.photo ?: Capability.NotImplemented, remote) {
                        remote = it
                    },
                photoMode = controls.photoMode,
                onPhotoMode = { mode -> run { session.setPhotoMode(mode) } },
                onAsk = { needed -> scope.launch { session.requestPermission(needed.permission) } },
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars),
            )
        }
        last?.takeIf { reviewing }?.let { media ->
            Review(media, onClose = { reviewing = false }, Modifier.fillMaxSize())
        }
    }
}

/**
 * The sheet's switches, each read from [capabilities] and the session's [controls] and changed
 * through [run]: the torch, the focus and exposure locks, and whether recordings take sound, which
 * is the app's own choice.
 */
private fun settingsOf(
    session: CameraSession,
    capabilities: CameraCapabilities?,
    controls: CameraControls,
    withSound: Boolean,
    run: (suspend () -> Unit) -> Unit,
    onSound: (Boolean) -> Unit,
): List<Setting> {
    val none = Capability.NotImplemented
    return listOf(
        Setting("Torch", capabilities?.torch ?: none, controls.torchEnabled) { run { session.setTorchEnabled(it) } },
        Setting("Focus lock", capabilities?.focusLock ?: none, controls.focusLocked) {
            run { session.setFocusLocked(it) }
        },
        Setting("Exposure lock", capabilities?.exposureLock ?: none, controls.exposureLocked) {
            run { session.setExposureLocked(it) }
        },
        Setting("Record sound", capabilities?.audio ?: none, withSound, onSound),
    )
}

/**
 * Runs [block], leaving things as they were where the camera refuses it: the settings show what
 * the camera can't do, so a refusal that gets this far is a race the app needn't report.
 */
private suspend fun attempt(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CaptureException) {
        println("Capture refused: ${e.message}")
    } catch (e: ControlException) {
        println("Setting refused: ${e.message}")
    } catch (e: MediaException) {
        println("Media failed: ${e.message}")
    }
}

/** The camera to open when the user hasn't picked one: the back camera, else the front one. */
private fun preferred(cameras: List<CameraInfo>): CameraInfo? =
    cameras.firstOrNull { it.facing == CameraFacing.BACK }
        ?: cameras.firstOrNull { it.facing == CameraFacing.FRONT }
        ?: cameras.firstOrNull()

/**
 * Shades the top of the screen under the status bar, so its light icons show over a bright scene.
 * Draws nothing where there's no status bar, as on the desktop.
 */
@Composable
private fun StatusBarScrim() {
    val top = with(LocalDensity.current) { WindowInsets.statusBars.getTop(this).toDp() }
    if (top > 0.dp) {
        val shade = listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent)
        Box(Modifier.fillMaxWidth().height(top * 2).background(Brush.verticalGradient(shade)))
    }
}
