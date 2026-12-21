package com.xlythe.camera.compose.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.NoCameras
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.DesktopMicrophone
import com.xlythe.camera.compose.media.DBusBindings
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
     * where it looked and what to install ([MediaRuntime.get]).
     */
    fun create(): CameraProvider {
        val runtime = try {
            MediaRuntime.get()
        } catch (e: MediaRuntimeException) {
            return NoCameras
        }
        val system = DesktopSystem.of(runtime.platform.os)
        val monitor = try {
            GstDeviceSource(
                runtime,
                // macOS's provider lists devices only when asked.
                polling = runtime.platform.os == DesktopOs.MACOS,
                facingOf = system::facing,
                // Linux's virtual cameras come and go as they're fed, which udev doesn't hear.
                loopbacks = if (system is LinuxSystem && !system.sandboxed) V4l2Loopbacks(runtime) else null,
            )
        } catch (e: IllegalStateException) {
            return NoCameras
        }
        val devices = if (system is LinuxSystem && system.sandboxed) {
            PortalDeviceSource(monitor) {
                system.pipeWireRemote()
                    ?.let { ProviderWatch.pipeWire(runtime, it, DBusBindings.get()) }
                    ?.let { GstDeviceSource(runtime, polling = false, system::facing, watch = it) }
            }
        } else {
            monitor
        }
        val catalog = EncoderCatalog(runtime)
        return DesktopCameraProvider(
            system, devices, GstStreamFactory(runtime, devices),
            library = DesktopLibrary.create(runtime.platform.os),
            captures = { preview ->
                DesktopCameraCapture(runtime, preview, { AudioInput.defaultMicrophone(catalog) })
            },
            microphone = DesktopMicrophone(runtime) { AudioInput.defaultMicrophone(catalog) },
        )
    }
}
