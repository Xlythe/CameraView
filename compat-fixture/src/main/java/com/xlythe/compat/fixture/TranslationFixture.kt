// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.Translation
import com.xlythe.view.camera.text.TranslatedText

@Composable
fun TranslationEveryArgument() {
    Translation(
        text = stub<TranslatedText?>(),
        modifier = stub<Modifier>(),
    )
}

@Composable
fun TranslationRequiredArguments() {
    Translation(
        text = stub<TranslatedText?>(),
    )
}
