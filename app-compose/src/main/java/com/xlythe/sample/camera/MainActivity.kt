package com.xlythe.sample.camera

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.ScreenLockRotation
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import com.xlythe.sample.camera.ui.theme.CameraViewTheme
import com.xlythe.view.camera.viewer.MediaView

/** The sample's screens: home lists the use cases; the viewer and editor open from captures. */
enum class Screen(val title: String) {
    HOME("CameraView"),
    CAMERA("Camera"),
    CALL("Video call"),
    CHAT("Alex"),
    SCAN("Scan"),
    VIEWER(""),
    EDITOR("Edit"),
}

/**
 * Hosts the sample's screens. The camera, the call and the scanner fill the whole window, under
 * the system bars, as such apps do; every other screen has a top bar with a way back.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        WindowCompat.enableEdgeToEdge(window)
        super.onCreate(savedInstanceState)
        setContent {
            CameraViewTheme {
                SampleApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SampleApp() {
    // The screens opened so far, home first, saved across a rotation.
    var stack by rememberSaveable { mutableStateOf(listOf(Screen.HOME)) }
    // The capture the viewer shows, and the editor edits.
    var viewerUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    // What the viewer's file turned out to be, and whether turning the phone looks round it.
    var viewerType by rememberSaveable { mutableIntStateOf(MediaView.UNKNOWN) }
    var gyroscope by rememberSaveable { mutableStateOf(false) }
    // A new file is nothing yet, until the viewer says what it is.
    LaunchedEffect(viewerUri) { viewerType = MediaView.UNKNOWN }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) {
            viewerUri = it
        }
    }
    // Keeps a screen's saved state while another is on top of it, such as the chat's messages
    // while the viewer shows one, and lets it go once the screen is closed.
    val screenStates = rememberSaveableStateHolder()
    val screen = stack.last()
    val open: (Screen) -> Unit = { stack = stack + it }
    val back: () -> Unit = {
        stack = stack.dropLast(1)
        if (screen !in stack) {
            screenStates.removeState(screen.name)
        }
    }
    BackHandler(enabled = stack.size > 1, onBack = back)
    // The camera, the call and the scanner are dark in either theme, so their status bar icons
    // are light.
    val window = LocalActivity.current?.window
    val dark = isSystemInDarkTheme()
    SideEffect {
        if (window != null) {
            WindowCompat.getInsetsController(window, window.decorView)
                .isAppearanceLightStatusBars = !dark && screen != Screen.CAMERA
                && screen != Screen.CALL && screen != Screen.SCAN
        }
    }

    if (screen == Screen.CAMERA) {
        CameraScreen(onView = { uri ->
            viewerUri = uri
            open(Screen.VIEWER)
        })
        return
    }
    if (screen == Screen.CALL) {
        CallScreen(onHangUp = back)
        return
    }
    if (screen == Screen.SCAN) {
        ScanScreen()
        return
    }
    if (screen == Screen.EDITOR) {
        // The editor has its own bar, with undo, redo and save.
        viewerUri?.let { picture ->
            EditorDemoScreen(
                uri = picture,
                // The copy shows in the viewer in place of the picture.
                onSaved = { saved ->
                    viewerUri = saved
                    back()
                },
                onClose = back,
            )
        }
        return
    }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        // The chat keeps clear of the navigation bar itself, since its camera reaches under it as
        // a keyboard does.
        contentWindowInsets = if (screen == Screen.CHAT) {
            ScaffoldDefaults.contentWindowInsets.only(
                WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
        } else {
            ScaffoldDefaults.contentWindowInsets
        },
        topBar = {
            TopAppBar(
                title = { Text(screen.title) },
                navigationIcon = {
                    if (screen != Screen.HOME) {
                        IconButton(onClick = back) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (screen == Screen.VIEWER) {
                        if ((viewerType == MediaView.PHOTOSPHERE
                                || viewerType == MediaView.SPHERICAL_VIDEO)
                            && hasRotationSensor(context)) {
                            IconButton(onClick = { gyroscope = !gyroscope }) {
                                Icon(if (gyroscope) Icons.Default.ScreenRotation
                                    else Icons.Default.ScreenLockRotation,
                                    contentDescription = "Look around by turning the phone")
                            }
                        }
                        IconButton(onClick = {
                            picker.launch(arrayOf("image/*", "video/*", "audio/*"))
                        }) {
                            Icon(Icons.Default.FolderOpen, contentDescription = "Open a file")
                        }
                        if (viewerUri != null && isEditable(viewerType)) {
                            IconButton(onClick = { open(Screen.EDITOR) }) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit")
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            screenStates.SaveableStateProvider(screen.name) {
                when (screen) {
                    Screen.HOME -> HomeScreen(onOpen = open)
                    Screen.CHAT -> ChatScreen(onView = { uri ->
                        viewerUri = uri
                        open(Screen.VIEWER)
                    })
                    Screen.VIEWER -> ViewerDemoScreen(
                        uri = viewerUri,
                        gyroscope = gyroscope,
                        onLoaded = { viewerType = it },
                    )
                    Screen.CAMERA, Screen.CALL, Screen.SCAN, Screen.EDITOR -> {}
                }
            }
        }
    }
}
