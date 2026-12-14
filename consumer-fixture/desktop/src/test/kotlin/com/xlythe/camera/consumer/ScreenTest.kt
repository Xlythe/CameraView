@file:OptIn(ExperimentalTestApi::class)

package com.xlythe.camera.consumer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.CameraSessionState
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/** The desktop app's screen, composed off screen, until the platform answers its open. */
class ScreenTest {
    @Test
    fun theScreenShowsWhatThePlatformAnswers() = runComposeUiTest {
        var state: CameraSessionState? = null
        setContent {
            Box(Modifier.size(640.dp, 480.dp)) { CameraScreen { state = it } }
        }
        waitUntil(timeoutMillis = 20_000) {
            state is CameraSessionState.Open ||
                state is CameraSessionState.Interrupted ||
                state is CameraSessionState.Failed
        }

        val picture = File(System.getProperty("consumer.screenshot"))
        picture.parentFile.mkdirs()
        assertTrue(ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", picture))
        println("The session: $state. The screen: $picture")
    }
}
