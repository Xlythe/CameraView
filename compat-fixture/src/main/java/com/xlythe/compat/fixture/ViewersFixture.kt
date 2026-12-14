// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.net.Uri
import android.widget.ImageView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.LargeImage
import com.xlythe.compose.camera.Media
import com.xlythe.compose.camera.Panorama
import com.xlythe.compose.camera.Photosphere
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TranslatedText
import java.io.File

@Composable
fun LargeImageEveryArgument() {
    LargeImage(
        modifier = stub<Modifier>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        onLoaded = stub<() -> Unit>(),
        onFailed = stub<() -> Unit>(),
    )
}

@Composable
fun LargeImageRequiredArguments() {
    LargeImage()
}

@Composable
fun PanoramaEveryArgument() {
    Panorama(
        modifier = stub<Modifier>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        onLoaded = stub<() -> Unit>(),
        onFailed = stub<() -> Unit>(),
    )
}

@Composable
fun PanoramaRequiredArguments() {
    Panorama()
}

@Composable
fun PhotosphereEveryArgument() {
    Photosphere(
        modifier = stub<Modifier>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        gyroscope = stub<Boolean>(),
        onLoaded = stub<() -> Unit>(),
        onFailed = stub<() -> Unit>(),
    )
}

@Composable
fun PhotosphereRequiredArguments() {
    Photosphere()
}

@Composable
fun MediaEveryArgument() {
    Media(
        modifier = stub<Modifier>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        type = stub<Int>(),
        gyroscope = stub<Boolean>(),
        tapToPlay = stub<Boolean>(),
        holdToPlay = stub<Boolean>(),
        showProgress = stub<Boolean>(),
        showError = stub<Boolean>(),
        scaleType = stub<ImageView.ScaleType>(),
        looping = stub<Boolean>(),
        volume = stub<Float>(),
        onLoaded = stub<(Int) -> Unit>(),
        onFailed = stub<() -> Unit>(),
        onPlaybackStarted = stub<() -> Unit>(),
        onPlaybackPaused = stub<() -> Unit>(),
        onPlaybackEnded = stub<() -> Unit>(),
    )
}

@Composable
fun MediaRequiredArguments() {
    Media()
}

@Composable
fun MediaEveryArgument2() {
    Media(
        modifier = stub<Modifier>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        type = stub<Int>(),
        gyroscope = stub<Boolean>(),
        tapToPlay = stub<Boolean>(),
        holdToPlay = stub<Boolean>(),
        showProgress = stub<Boolean>(),
        showError = stub<Boolean>(),
        scaleType = stub<ImageView.ScaleType>(),
        looping = stub<Boolean>(),
        volume = stub<Float>(),
        recognizedText = stub<RecognizedText?>(),
        translatedText = stub<TranslatedText?>(),
        onLoaded = stub<(Int) -> Unit>(),
        onFailed = stub<() -> Unit>(),
        onPlaybackStarted = stub<() -> Unit>(),
        onPlaybackPaused = stub<() -> Unit>(),
        onPlaybackEnded = stub<() -> Unit>(),
    )
}

@Composable
fun MediaRequiredArguments2() {
    Media()
}

@Composable
fun MediaEveryArgument3() {
    Media(
        modifier = stub<Modifier>(),
        file = stub<File?>(),
        uri = stub<Uri?>(),
        type = stub<Int>(),
        gyroscope = stub<Boolean>(),
        tapToPlay = stub<Boolean>(),
        holdToPlay = stub<Boolean>(),
        showProgress = stub<Boolean>(),
        hdr = stub<Boolean>(),
        showError = stub<Boolean>(),
        onLoaded = stub<(Int) -> Unit>(),
        onFailed = stub<() -> Unit>(),
    )
}

@Composable
fun MediaRequiredArguments3() {
    Media(
        hdr = stub<Boolean>(),
    )
}
