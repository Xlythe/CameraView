package com.xlythe.sample.multiplatform

import androidx.compose.runtime.Composable

/** None: a browser keeps a site's camera permission in its own settings, which a page can't open. */
@Composable
internal actual fun rememberSettingsOpener(): (() -> Unit)? = null
