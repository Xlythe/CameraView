package com.xlythe.camera.consumer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What each app here shows: a session on the platform's own cameras through the published module,
 * the first camera in a viewfinder, and what the session reports, which also goes to [onState].
 */
@Composable
fun CameraScreen(onState: (CameraSessionState) -> Unit = {}) {
    val session = rememberCameraSession()
    val cameras by session.cameras.collectAsState()
    val state by session.state.collectAsState()
    LaunchedEffect(session) {
        // The first camera the platform lists, or, with none listed after a moment, an ID no camera
        // has: either way, the open shows how the platform answers.
        val first = withTimeoutOrNull(3_000) { session.cameras.first { it.isNotEmpty() } }
        session.open(first?.first()?.id ?: CameraId("none"))
    }
    LaunchedEffect(state) { onState(state) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Viewfinder(session, Modifier.fillMaxSize())
        BasicText(
            "${cameras.size} camera(s)\n$state",
            Modifier.align(Alignment.BottomStart).padding(16.dp),
            style = TextStyle(color = Color.White, fontSize = 14.sp),
        )
    }
}
