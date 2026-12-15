package com.xlythe.sample.multiplatform

import androidx.compose.runtime.Composable

/**
 * Opens the system's settings where the user lets this app use the camera, or null where the
 * platform has none to open.
 */
@Composable
internal expect fun rememberSettingsOpener(): (() -> Unit)?
