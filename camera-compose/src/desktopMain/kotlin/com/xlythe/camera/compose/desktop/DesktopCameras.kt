package com.xlythe.camera.compose.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.NoCameras
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.DesktopLibrary
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.EncoderCatalog
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.MediaRuntimeException

/**
 * The desktop's cameras for as long as the call stays in the composition: the device monitor
 * runs while it does, and every camera it opened is closed as it leaves.
 */
@Composable
internal fun rememberDesktopCameraProvider(): CameraProvider {
    val provider = remember { DesktopCameras.create() }
    DisposableEffect(provider) {
        onDispose { (provider as? AutoCloseable)?.close() }
    }
    return provider
}

/** Builds the desktop's camera provider on the GStreamer runtime this machine has. */
internal object DesktopCameras {
    /**
     * A provider over the process's GStreamer runtime, or [NoCameras] where there's none, so an
     * app without the runtime lists no cameras rather than crashing; the runtime's lookup says
     * where it looked and what to install ([MediaRuntime.get]). Test patterns are listed in place
     * of the cameras where [PatternDevices.PROPERTY] names them.
     */
    fun create(): CameraProvider {
        val runtime = try {
            MediaRuntime.get()
        } catch (e: MediaRuntimeException) {
            return NoCameras
        }
        patterns(runtime)?.let { return it }
        val system = DesktopSystem.of(runtime.platform.os)
        val monitor = try {
            GstDeviceSource(
                runtime,
                // macOS's provider lists devices only when asked.
                polling = runtime.platform.os == DesktopOs.MACOS,
                facingOf = system::facing,
            )
        } catch (e: IllegalStateException) {
            return NoCameras
        }
        val catalog = EncoderCatalog(runtime)
        return DesktopCameraProvider(
            system, monitor, GstStreamFactory(runtime, monitor),
            library = DesktopLibrary.create(runtime.platform.os),
            captures = { preview ->
                DesktopCameraCapture(runtime, preview, { AudioInput.defaultMicrophone(catalog) })
            },
        )
    }

    /**
     * The test patterns [PatternDevices.PROPERTY] names as the cameras, in place of the
     * machine's, or null where it names none.
     */
    private fun patterns(runtime: MediaRuntime): CameraProvider? {
        val patterns = PatternDevices.patternsIn(System.getProperty(PatternDevices.PROPERTY))
        if (patterns.isEmpty()) return null
        val os = runtime.platform.os
        val devices = PatternDevices(runtime, os, patterns)
        return DesktopCameraProvider(
            GrantedSystem(os), devices, GstStreamFactory(runtime, devices),
            library = DesktopLibrary.create(os),
            // A test tone for the microphone, as the cameras are test patterns.
            captures = { preview -> DesktopCameraCapture(runtime, preview, { TEST_TONE }) },
        )
    }
}

/** The sound a recording takes in place of a microphone where the cameras are test patterns. */
private val TEST_TONE = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")
