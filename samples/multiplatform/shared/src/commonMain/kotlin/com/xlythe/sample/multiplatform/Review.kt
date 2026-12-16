package com.xlythe.sample.multiplatform

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.Media
import com.xlythe.camera.compose.MediaViewer
import com.xlythe.camera.compose.rememberPlaybackState

/**
 * The last capture full screen: a picture as it was taken, or a video playing once, with a button
 * to play it again or pause, and one back to the camera.
 */
@Composable
internal fun Review(media: Media, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val playback = rememberPlaybackState()
    val isVideo = media.mimeType.value.startsWith("video/")
    Box(modifier.background(Color.Black)) {
        MediaViewer(media, Modifier.fillMaxSize(), state = playback)
        Row(
            Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(24.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            ReviewButton("Back to the camera", onClose) { close(it) }
            if (isVideo) {
                val playing = playback.isPlaying
                ReviewButton(if (playing) "Pause" else "Play", {
                    if (playing) playback.pause() else playback.play()
                }) { if (playing) pause(it) else play(it) }
            }
        }
    }
}

/** A dark round button that draws its own [glyph] in white. */
@Composable
private fun ReviewButton(
    description: String,
    onClick: () -> Unit,
    glyph: DrawScope.(Color) -> Unit,
) {
    Box(
        Modifier.size(56.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.5f))
            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(20.dp)) { glyph(Color.White) }
    }
}

/** A cross. */
private fun DrawScope.close(color: Color) {
    val stroke = size.minDimension / 7
    drawLine(color, Offset.Zero, Offset(size.width, size.height), stroke, StrokeCap.Round)
    drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
}

/** A triangle pointing the way time runs. */
private fun DrawScope.play(color: Color) {
    val path = Path().apply {
        moveTo(size.width * 0.15f, 0f)
        lineTo(size.width, size.height / 2)
        lineTo(size.width * 0.15f, size.height)
        close()
    }
    drawPath(path, color)
}

/** Two bars. */
private fun DrawScope.pause(color: Color) {
    val bar = size.width * 0.32f
    drawRect(color, Offset(size.width * 0.1f, 0f), Size(bar, size.height))
    drawRect(color, Offset(size.width * 0.58f, 0f), Size(bar, size.height))
}
