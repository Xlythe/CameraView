package com.xlythe.compose.camera

import androidx.compose.runtime.snapshotFlow
import com.xlythe.view.camera.Barcode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/**
 * The barcodes the camera finds, as a flow that scans only while it is collected.
 *
 * Collecting starts [CameraController.enterBarcodeScanner] once the camera is open, and starts it
 * again each time the camera opens again, as it does when the app comes back to the foreground.
 * Closing the camera stops the scanner, and so does ending the collection, which calls
 * [CameraController.exitBarcodeScanner]. So a screen that collects it with the lifecycle scans
 * exactly while it is shown, with no bookkeeping of its own.
 *
 * Each list is what one frame showed, empty when it showed none. A collector slower than the
 * scanner gets the newest. [formats] are those [CameraController.enterBarcodeScanner] takes: QR
 * codes when none are given.
 *
 * The camera's being open is read from [CameraController.state], so this needs a controller that
 * publishes it, as the one [rememberCameraController] makes does. Don't also enter the scanner
 * yourself while collecting: it can't be started twice.
 *
 * ```
 * val controller = rememberCameraController()
 * val barcodes by controller.barcodes(Barcode.Format.QR_CODE)
 *     .collectAsStateWithLifecycle(initialValue = emptyList())
 * Camera(controller = controller)
 * ```
 */
fun CameraController.barcodes(@Barcode.Format vararg formats: Int): Flow<List<Barcode>> {
    val controller = this
    val asked = formats.copyOf()
    return callbackFlow {
        // The camera closing stops the scanner itself, so only an opening needs an answer.
        val scanning = launch {
            snapshotFlow { controller.state != null }
                .distinctUntilChanged()
                .collect { open ->
                    if (open) {
                        controller.enterBarcodeScanner({ barcodes -> trySend(barcodes) }, *asked)
                    }
                }
        }
        awaitClose {
            scanning.cancel()
            controller.exitBarcodeScanner()
        }
    }
        .conflate()
        // The scanner is the view's, entered and exited on the main thread.
        .flowOn(Dispatchers.Main.immediate)
}
