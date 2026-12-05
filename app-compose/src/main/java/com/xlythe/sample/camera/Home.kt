package com.xlythe.sample.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable

/** A use case on the home screen: the screen it opens, its icon, and what it shows. */
internal data class UseCase(val screen: Screen, val icon: ImageVector, val summary: String)

/** The use cases, in the order home lists them. */
internal val USE_CASES = listOf(
    UseCase(Screen.CAMERA, Icons.Default.CameraAlt, "Full-screen photo and video"),
    UseCase(Screen.STREAM, Icons.Default.Videocam, "Play the camera's live stream"),
    UseCase(Screen.SCAN, Icons.Default.QrCodeScanner, "Read QR codes and barcodes"),
)

/** The sample's home: a row for each use case, which opens its screen. */
@Composable
fun HomeScreen(onOpen: (Screen) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
        items(USE_CASES) { useCase ->
            ListItem(
                modifier = Modifier.clickable { onOpen(useCase.screen) },
                leadingContent = {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            useCase.icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                },
                headlineContent = { Text(useCase.screen.title) },
                supportingContent = { Text(useCase.summary) },
            )
        }
    }
}
