package com.xlythe.sample.multiplatform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.awt.Desktop
import java.net.URI

/** The camera page of the privacy settings, where this OS has one the app can open. */
@Composable
internal actual fun rememberSettingsOpener(): (() -> Unit)? = remember {
    settingsPage()?.let { page -> { Desktop.getDesktop().browse(page) } }
}

/**
 * System Settings' camera page on macOS, and Settings' on Windows. Linux desktops have no common
 * one, so there's none there.
 */
private fun settingsPage(): URI? {
    if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        return null
    }
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        "mac" in os -> URI("x-apple.systempreferences:com.apple.preference.security?Privacy_Camera")
        "windows" in os -> URI("ms-settings:privacy-webcam")
        else -> null
    }
}
