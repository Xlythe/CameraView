package com.xlythe.sample.multiplatform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.launch

/**
 * The app: the camera full screen, with a grid over it, its state shown as an icon where there's
 * something to say, and a picker for the cameras the system has.
 *
 * It asks for the camera once as it starts, as a camera app does; the library never asks by
 * itself. Then it opens the camera the user picked, or its own choice, and the session's state
 * says the rest.
 */
@Composable
fun CameraApp() {
    val session = rememberCameraSession()
    val state by session.state.collectAsState()
    val cameras by session.cameras.collectAsState()
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<CameraId?>(null) }
    var asked by remember { mutableStateOf(false) }
    var permission by remember { mutableStateOf<PermissionStatus?>(null) }
    var grid by remember { mutableStateOf(false) }
    val camera = cameras.firstOrNull { it.id == picked } ?: preferred(cameras)

    LaunchedEffect(session) {
        permission = session.requestPermission(Permission.CAMERA)
        asked = true
    }
    // Opens the camera as it changes: picked, or the app's choice as cameras come and go.
    LaunchedEffect(asked, camera?.id) {
        if (asked && camera != null) session.open(camera.id)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Viewfinder(session, Modifier.fillMaxSize()) {
            if (grid) ThirdsGrid()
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
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        )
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
