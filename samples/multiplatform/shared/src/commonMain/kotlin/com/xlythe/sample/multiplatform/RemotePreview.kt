package com.xlythe.sample.multiplatform

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FrameLoopback
import com.xlythe.camera.compose.FrameOptions
import com.xlythe.camera.compose.streamFrames
import com.xlythe.camera.compose.toImageBitmap

/**
 * What a peer the camera streams to sees: the session's frames sent through a loopback link as
 * slow as a network's, drawn as they arrive, upright and mirrored as the viewfinder shows them.
 * An app streaming to a real peer swaps the loopback for its own transport.
 */
@Composable
internal fun RemotePreview(session: CameraSession, modifier: Modifier = Modifier) {
    val loopback = remember { FrameLoopback(delayMillis = LINK_DELAY_MILLIS) }
    LaunchedEffect(session, loopback) {
        session.streamFrames(FrameOptions(FrameFormat.BGRA_8888, maxDimension = 320), loopback)
    }
    val frame by loopback.frame.collectAsState()
    Box(
        modifier.size(120.dp, 160.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
            .semantics { contentDescription = "Remote preview" },
    ) {
        frame?.let { arrived ->
            val image = remember(arrived) { arrived.toImageBitmap() }
            val turned = arrived.rotationDegrees % 180 != 0
            Image(
                image,
                contentDescription = null,
                Modifier.size(if (turned) 160.dp else 120.dp, if (turned) 120.dp else 160.dp)
                    .graphicsLayer {
                        rotationZ = arrived.rotationDegrees.toFloat()
                        if (arrived.mirrored) scaleX = -1f
                    },
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/** How long the loopback takes to carry a frame, as a slow network does. */
private const val LINK_DELAY_MILLIS = 150L
