package com.xlythe.sample.camera

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.xlythe.sample.camera.ui.theme.CameraViewTheme

/** The sample's screens: home lists the use cases; the viewer and editor open from captures. */
enum class Screen(val title: String) {
    HOME("CameraView"),
    CAMERA("Camera"),
    CALL("Video call"),
    SCAN("Scan"),
    VIEWER(""),
    EDITOR("Edit"),
}

/**
 * Hosts the sample's screens. The camera and the call fill the whole window, under the system
 * bars, as camera and call apps do; every other screen has a top bar with a way back.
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
    // The capture the viewer shows, once it turns out to be one the editor can edit.
    var editableUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    val screen = stack.last()
    val open: (Screen) -> Unit = { stack = stack + it }
    val back: () -> Unit = { stack = stack.dropLast(1) }
    BackHandler(enabled = stack.size > 1, onBack = back)
    // The camera and the call are dark in either theme, so their status bar icons are light.
    val window = LocalActivity.current?.window
    val dark = isSystemInDarkTheme()
    SideEffect {
        if (window != null) {
            WindowCompat.getInsetsController(window, window.decorView)
                .isAppearanceLightStatusBars = !dark && screen != Screen.CAMERA
                && screen != Screen.CALL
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
                    val editable = editableUri
                    if (screen == Screen.VIEWER && editable != null) {
                        IconButton(onClick = {
                            viewerUri = editable
                            open(Screen.EDITOR)
                        }) {
                            Icon(Icons.Default.Edit, contentDescription = "Edit")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (screen) {
                Screen.HOME -> HomeScreen(onOpen = open)
                Screen.SCAN -> QrCodeDemoScreen()
                Screen.VIEWER -> ViewerDemoScreen(
                    initialUri = viewerUri,
                    onEditable = { editableUri = it },
                )
                Screen.CAMERA, Screen.CALL, Screen.EDITOR -> {}
            }
        }
    }
}
