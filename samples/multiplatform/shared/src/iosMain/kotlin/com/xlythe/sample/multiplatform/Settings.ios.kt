package com.xlythe.sample.multiplatform

import androidx.compose.runtime.Composable
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString

/** The app's page in Settings, where its camera and microphone switches are. */
@Composable
internal actual fun rememberSettingsOpener(): (() -> Unit)? = ::openSettings

/** Opens the app's page in Settings. */
private fun openSettings() {
    val page = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
    UIApplication.sharedApplication.openURL(
        page, options = emptyMap<Any?, Any>(), completionHandler = null)
}
