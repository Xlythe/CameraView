package com.xlythe.sample.multiplatform

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.Media
import com.xlythe.camera.compose.MediaViewer
import com.xlythe.camera.compose.rememberPlaybackState

/** The red of the record button. */
private val RecordRed = Color(0xFFE53935)

/**
 * The row under the viewfinder: the last capture to look at again, the shutter, and the record
 * button. Each greys out while the camera can't do what it's for.
 */
@Composable
internal fun CaptureBar(
    last: Media?,
    canTakePicture: Boolean,
    canRecord: Boolean,
    isRecording: Boolean,
    onReview: () -> Unit,
    onShutter: () -> Unit,
    onRecord: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (last != null && !isRecording) LastCapture(last, onReview) else Spacer(Modifier.size(52.dp))
        Shutter(enabled = canTakePicture && !isRecording, onClick = onShutter)
        RecordButton(isRecording, enabled = canRecord || isRecording, onClick = onRecord)
    }
}

/** A white ring around a white disc, as camera apps draw their shutter. */
@Composable
private fun Shutter(enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(76.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .border(4.dp, Color.White, CircleShape)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Take a picture" },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(60.dp).clip(CircleShape).background(Color.White))
    }
}

/** A red disc that becomes a red square while recording, to stop. */
@Composable
private fun RecordButton(isRecording: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val side by animateDpAsState(if (isRecording) 22.dp else 30.dp)
    val corner by animateDpAsState(if (isRecording) 5.dp else 15.dp)
    val ring by animateColorAsState(if (isRecording) RecordRed else Color.White)
    Box(
        Modifier.size(52.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .border(3.dp, ring, CircleShape)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (isRecording) "Stop recording" else "Start recording" },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(side).clip(RoundedCornerShape(corner)).background(RecordRed))
    }
}

/** The last picture or video, small and round, which opens it full screen. */
@Composable
private fun LastCapture(media: Media, onClick: () -> Unit) {
    Box(
        Modifier.size(52.dp)
            .border(2.dp, Color.White, CircleShape)
            .clip(CircleShape)
            .background(Color.Black)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Show the last capture" },
    ) {
        // A paused player shows a video's first frame, which is all a thumbnail needs.
        MediaViewer(
            media,
            Modifier.fillMaxSize(),
            state = rememberPlaybackState(playing = false),
            contentScale = ContentScale.Crop,
        )
    }
}
