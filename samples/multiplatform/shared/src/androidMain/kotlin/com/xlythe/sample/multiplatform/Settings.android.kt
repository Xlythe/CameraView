package com.xlythe.sample.multiplatform

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** The app's page in the system settings, where its permissions are. */
@Composable
internal actual fun rememberSettingsOpener(): (() -> Unit)? {
    val context = LocalContext.current
    return remember(context) {
        {
            val page = Uri.fromParts("package", context.packageName, null)
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, page)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
